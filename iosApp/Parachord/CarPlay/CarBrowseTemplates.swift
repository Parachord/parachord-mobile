import CarPlay
import SwiftUI
import Shared
import UIKit

// MARK: - CarPlay browse lists
//
// Renders the shared car browse tree (`CarBrowse` in shared/commonMain, the
// tree Android Auto shows) as `CPListTemplate`s. The tree decides the rows,
// their order and caps (500 playlist tracks, 100 loved songs) and what a tap
// plays; this file only draws it:
//
// - A browsable row pushes the list of its children.
// - A playable row asks `carPlayRequest` what to play, starts it on the app's
//   one coordinator (`AppPlayback.shared`) and shows `CPNowPlayingTemplate`.
//   A stale id (null request) plays nothing and pushes nothing. Only the
//   latest tap plays: a new tap or a disconnect cancels a play still waiting
//   (on a cold launch it waits for the bootstrap).
// - Rows beyond `CPListTemplate.maximumItemCount` (the car's own limit) are
//   dropped. An empty list shows one disabled row from `carBrowseEmptyMessage`.
// - Artwork loads after the list is shown (`CarArtwork`), at most a few at a
//   time. Once the list is popped no new loads start (in-flight ones finish).

@MainActor
final class CarBrowseTemplates: NSObject, CPInterfaceControllerDelegate, CPTabBarTemplateDelegate {
    private weak var interfaceController: CPInterfaceController?
    private let container = IosContainer.companion.shared
    /// Artwork loads per list, keyed by the UUID in the list's `userInfo`
    /// (an object address can be reused by the next list pushed), cancelled
    /// once that list leaves the stack.
    private var artworkTasks: [UUID: Task<Void, Never>] = [:]
    /// The tapped row's play, while it waits. A newer tap or a disconnect cancels it.
    private var playTask: Task<Void, Never>?
    /// Also told when a template disappears: this class is the interface
    /// controller's one delegate (`CarNowPlaying`'s Up Next list uses it).
    var onTemplateDidDisappear: ((CPTemplate) -> Void)?

    private static let maxArtworkLoads = 4

    /// Lists pushed onto the stack (not the tabs), by parent id, so a change the
    /// shared tree announces (a friend's late list or cover) can rebuild one on screen.
    private var pushedLists: [(template: CPListTemplate, id: String, title: String)] = []
    private var childrenWatch: Cancellable?

    init(interfaceController: CPInterfaceController) {
        self.interfaceController = interfaceController
        super.init()
        // The shared tree's onChildrenChanged (Android notifies its media session the same way).
        childrenWatch = container.watchCarChildrenChanges { [weak self] parentId in
            Task { @MainActor in await self?.childrenChanged(parentId) }
        }
    }

    /// Rebuilds every list on screen for [parentId], a tab or a pushed list.
    private func childrenChanged(_ parentId: String) async {
        let lists = tabLists.filter { $0.id == parentId } + pushedLists.filter { $0.id == parentId }
        for list in lists {
            await refresh(list.template, for: list.id, title: list.title)
        }
    }

    /// The list of [parentId]'s children, titled [title].
    func list(for parentId: String, title: String) async -> CPListTemplate {
        let (sections, artwork) = await buildSections(for: parentId, title: title)
        let template = CPListTemplate(title: title, sections: sections)
        loadArtwork(artwork, for: template)
        return template
    }

    private var tabLists: [(template: CPListTemplate, id: String, title: String)] = []

    /// The root as a tab bar: one list per root folder, with desktop's icon.
    func rootTabs(for rootId: String) async -> CPTemplate {
        let folders: [CarItem]
        do { folders = try await container.carChildren(parentId: rootId) } catch {
            NSLog("CARPLAY root failed: \(error)")
            folders = []
        }
        let limit = CPTabBarTemplate.maximumTabCount
        var lists: [CPListTemplate] = []
        tabLists = []
        for folder in folders.prefix(limit) where folder.isBrowsable {
            let list = await self.list(for: folder.id, title: folder.title)
            list.tabTitle = folder.title
            list.tabImage = Self.tabImage(for: folder)
            lists.append(list)
            tabLists.append((list, folder.id, folder.title))
        }
        if lists.isEmpty {
            return await list(for: rootId, title: "Parachord")
        }
        let bar = CPTabBarTemplate(templates: lists)
        bar.delegate = self
        return bar
    }

    private static func tabImage(for folder: CarItem) -> UIImage {
        let fallback = UIImage(systemName: "music.note.list") ?? UIImage()
        guard let tab = CarBrowseKt.carTabIcon(id: folder.id) else {
            return CarArtwork.placeholder(for: folder) ?? fallback
        }
        let icon = CarBrowseKt.carTabAppIcon(tab: tab)
        let renderer = ImageRenderer(content: PCIcon(icon: icon, size: 24, tint: .black))
        renderer.scale = CarArtwork.displayScale
        guard let image = renderer.uiImage else { return fallback }
        return image.withRenderingMode(.alwaysTemplate)
    }

    /// Rebuilds [template]'s rows in place (a tab selected again, so Home and
    /// Recommendations fill in after a cold start). Its artwork loads restart.
    func refresh(_ template: CPListTemplate, for parentId: String, title: String) async {
        let (sections, artwork) = await buildSections(for: parentId, title: title)
        // The car disconnected, the tabs were rebuilt or the list was popped while this loaded.
        guard tabLists.contains(where: { $0.template === template })
            || pushedLists.contains(where: { $0.template === template }) else { return }
        if let old = template.userInfo as? UUID {
            artworkTasks[old]?.cancel()
            artworkTasks[old] = nil
        }
        template.updateSections(sections)
        loadArtwork(artwork, for: template)
    }

    private func buildSections(for parentId: String, title: String) async -> ([CPListSection], [(CPListItem, CarItem)]) {
        let children: [CarItem]
        do {
            children = try await container.carChildren(parentId: parentId)
        } catch {
            NSLog("CARPLAY children(\(parentId)) failed: \(error)")
            children = []
        }
        let limit = CPListTemplate.maximumItemCount
        let shown = Array(children.prefix(limit))
        if children.count > shown.count {
            NSLog("CARPLAY \(parentId): showing \(shown.count) of \(children.count) rows (car limit \(limit))")
        }

        // Each run of one `group` ("Top 10", "Albums") is a section with that
        // header, as Android Auto draws the group-title hint.
        var sections: [CPListSection] = []
        var run: [CPListItem] = []
        var runGroup: String? = nil
        var artwork: [(CPListItem, CarItem)] = []
        func closeRun() {
            guard !run.isEmpty else { return }
            if let header = runGroup {
                sections.append(CPListSection(items: run, header: header, sectionIndexTitle: nil))
            } else {
                sections.append(CPListSection(items: run))
            }
            run = []
        }
        for item in shown {
            if item.group != runGroup {
                closeRun()
                runGroup = item.group
            }
            let row = makeRow(item, parentId: parentId, listTitle: title)
            run.append(row)
            // Every row but a Play or Shuffle row loads its own picture (shared rule):
            // friends' avatars and recommendation covers included.
            if CarBrowseKt.carRowShowsOwnArtwork(kind: item.kind) {
                artwork.append((row, item))
            }
        }
        closeRun()
        if sections.isEmpty {
            let emptyText = CarSetupKt.carBrowseEmptyMessage(
                needsSetup: container.carNeedsSetup(),
                defaultMessage: "Nothing here yet"
            )
            let empty = CPListItem(text: emptyText, detailText: nil)
            empty.isEnabled = false
            sections = [CPListSection(items: [empty])]
        }

        return (sections, artwork)
    }

    /// Stop every artwork load and a pending play (the car disconnected).
    func cancelAll() {
        tabLists = []
        pushedLists = []
        childrenWatch?.cancel()
        childrenWatch = nil
        artworkTasks.values.forEach { $0.cancel() }
        artworkTasks.removeAll()
        playTask?.cancel()
        playTask = nil
    }

    // MARK: Rows

    private func makeRow(_ item: CarItem, parentId: String, listTitle: String) -> CPListItem {
        // A third line (a friend's artist) joins the detail line: a CarPlay row has two.
        let detail = [item.subtitle, item.detailLine].compactMap { $0 }.joined(separator: " · ")
        let row = CPListItem(text: item.title, detailText: detail.isEmpty ? nil : detail,
                             image: CarArtwork.placeholder(for: item))
        if item.isBrowsable { row.accessoryType = .disclosureIndicator }
        row.handler = { [weak self] _, completion in
            guard let self else { completion(); return }
            if item.isBrowsable {
                Task { @MainActor in
                    await self.open(item)
                    completion()
                }
            } else if item.isPlayable {
                self.playTask?.cancel()
                self.playTask = Task { @MainActor in
                    await self.play(item, parentId: parentId, listTitle: listTitle)
                    completion()
                }
            } else {
                completion()
            }
        }
        return row
    }

    private func open(_ item: CarItem) async {
        let child = await list(for: item.id, title: item.title)
        guard CarPlaySession.shared.isConnected else { return }
        pushedLists.append((child, item.id, item.title))
        interfaceController?.pushTemplate(child, animated: true, completion: nil)
    }

    private func play(_ item: CarItem, parentId: String, listTitle: String) async {
        // A CarPlay-only launch may still be loading the plugin host; nothing
        // resolves without it.
        await AppBootstrap.shared.start()
        // An on-air friend in For You: listen along, as the phone's friend row does.
        if let friend = try? await container.carListenAlongFriend(id: item.id) {
            guard !Task.isCancelled, CarPlaySession.shared.isConnected else { return }
            ListenAlongController.shared.start(friend)
            showNowPlaying()
            return
        }
        let request: CarPlayRequest?
        do {
            request = try await container.carPlayRequest(id: item.id)
        } catch {
            NSLog("CARPLAY playRequest(\(item.id)) failed: \(error)")
            request = nil
        }
        guard let request else {
            // Nothing to play: say why, in the shared rule's own words, instead of
            // leaving the tap unanswered.
            NSLog("CARPLAY nothing to play for \(item.id)")
            // Cancelling the Swift task doesn't cancel the Kotlin call behind it, so
            // an abandoned tap can still come back: never present its modal.
            guard !Task.isCancelled, CarPlaySession.shared.isConnected else { return }
            if let message = try? await container.carPlayMessage(id: item.id) {
                say(message)
            }
            return
        }
        // A newer tap or a disconnect while this waited (the bootstrap, the
        // database read) wins: don't start playback for a car that's gone.
        guard !Task.isCancelled, CarPlaySession.shared.isConnected else {
            NSLog("CARPLAY dropped the play of \(item.id) (superseded or disconnected)")
            return
        }
        // Shared CarBrowse names the queue's own "Playing from" (album, artist,
        // playlist, the loves, Collection Radio); the parent list is only a fallback.
        let context = request.context ?? container.carPlaybackContext(parentId: parentId, title: listTitle)
        AppPlayback.shared.coordinator.setQueue(
            request.tracks,
            startIndex: Int(request.startIndex),
            context: context,
            shuffle: request.shuffle?.boolValue
        )
        showNowPlaying()
    }

    /// A tap with nothing to play says why, as the phone's own notice does. CarPlay
    /// allows one modal at a time: ours replaces any alert already up.
    private func say(_ message: String?) {
        guard let message, !message.isEmpty, let ic = interfaceController else { return }
        guard !Task.isCancelled, CarPlaySession.shared.isConnected else { return }
        let alert = CPAlertTemplate(titleVariants: [message], actions: [
            // Weak, or the controller → alert → action → controller cycle outlives the car.
            CPAlertAction(title: CarMessages.shared.DISMISS, style: .default) { [weak ic] _ in
                MainActor.assumeIsolated { ic?.dismissTemplate(animated: true) { _, _ in } }
            },
        ])
        // A completion is always given: CarPlay raises an exception when a presentation
        // fails and no completion was passed.
        if ic.presentedTemplate is CPAlertTemplate {
            ic.dismissTemplate(animated: false) { [weak ic] dismissed, _ in
                guard dismissed else { return }
                MainActor.assumeIsolated { ic?.presentTemplate(alert, animated: true) { _, _ in } }
            }
        } else {
            ic.presentTemplate(alert, animated: true) { _, _ in }
        }
    }

    private func showNowPlaying() {
        guard let ic = interfaceController else { return }
        let nowPlaying = CPNowPlayingTemplate.shared
        if ic.topTemplate === nowPlaying { return }
        ic.pushTemplate(nowPlaying, animated: true, completion: nil)
    }

    // MARK: Artwork

    private func loadArtwork(_ rows: [(CPListItem, CarItem)], for template: CPListTemplate) {
        guard !rows.isEmpty else { return }
        let key = UUID()
        template.userInfo = key
        // Read the candidates now: the resolver-cache fallback is main-actor state.
        let jobs = rows.map { ($0.0, CarArtwork.candidates(for: $0.1)) }.filter { !$0.1.isEmpty }
        artworkTasks[key] = Task { @MainActor [weak self] in
            await withTaskGroup(of: Void.self) { group in
                var running = 0
                for (row, urls) in jobs {
                    if Task.isCancelled { break }
                    if running >= Self.maxArtworkLoads {
                        await group.next()
                        running -= 1
                    }
                    group.addTask { @MainActor in
                        if let image = await CarArtwork.image(forFirstOf: urls), !Task.isCancelled {
                            row.setImage(image)
                        }
                    }
                    running += 1
                }
            }
            self?.artworkTasks[key] = nil   // a UUID is never reused, so this is only ours
        }
    }

    // MARK: CPTabBarTemplateDelegate

    nonisolated func tabBarTemplate(_ tabBarTemplate: CPTabBarTemplate, didSelect selectedTemplate: CPTemplate) {
        MainActor.assumeIsolated {
            guard let tab = tabLists.first(where: { $0.template === selectedTemplate }) else { return }
            Task { @MainActor [weak self] in
                await self?.refresh(tab.template, for: tab.id, title: tab.title)
            }
        }
    }

    // MARK: CPInterfaceControllerDelegate

    nonisolated func templateDidDisappear(_ aTemplate: CPTemplate, animated: Bool) {
        MainActor.assumeIsolated {
            onTemplateDidDisappear?(aTemplate)
            // Covered by a pushed list it's still on the stack; popped, it isn't.
            guard let ic = interfaceController,
                  !ic.templates.contains(where: { $0 === aTemplate }) else { return }
            pushedLists.removeAll { $0.template === aTemplate }
            guard let key = aTemplate.userInfo as? UUID else { return }
            artworkTasks[key]?.cancel()
            artworkTasks[key] = nil
        }
    }
}

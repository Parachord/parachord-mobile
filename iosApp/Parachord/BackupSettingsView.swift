import SwiftUI
import UniformTypeIdentifiers
import Shared

// MARK: - Settings › Backup

/// Backup and restore of everything the app stores.
///
/// The flow is shared (`IosBackup` over `BackupService`): this draws it, asks
/// for the passphrase, hands files to and from the system picker, and — after
/// a restore — clears the image caches it owns and asks the person to reopen
/// Parachord, since a running process holds too much of the old state for the
/// new data to be safe in place.
struct BackupTab: View {
    /// Owned by `SettingsView`: a restore or a finished export must survive the
    /// person switching tabs mid-flow.
    @Bindable var model: BackupModel

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            label(BackupCopy.shared.SECTION_TITLE)
            Text(BackupCopy.shared.SECTION_DETAIL)
                .font(.system(size: 12)).foregroundStyle(PC.fg3)
                .padding(.horizontal, 20)

            // ── Back up ─────────────────────────────────────────────
            VStack(spacing: 6) {
                Button {
                    model.beginBackup()
                } label: {
                    Text(BackupCopy.shared.BACKUP_BUTTON)
                        .font(.system(size: 15, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .background(PC.fillAccent)
                        .foregroundStyle(.white)
                        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)
                .disabled(model.busy)

                Text(BackupCopy.shared.BACKUP_DETAIL)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, 20).padding(.top, 14)

            // ── Restore ─────────────────────────────────────────────
            VStack(spacing: 6) {
                Button {
                    model.showImporter = true
                } label: {
                    Text(BackupCopy.shared.RESTORE_BUTTON)
                        .font(.system(size: 15, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .stroke(PC.fg3.opacity(0.4), lineWidth: 1)
                        )
                        .foregroundStyle(PC.fg1)
                }
                .buttonStyle(.plain)
                .disabled(model.busy)

                Text(BackupCopy.shared.RESTORE_DETAIL)
                    .font(.system(size: 12)).foregroundStyle(PC.fg3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, 20).padding(.top, 18)

            Text(BackupCopy.shared.PASSPHRASE_NOTE)
                .font(.system(size: 12)).foregroundStyle(PC.fg3)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 20).padding(.top, 18)

            if model.busy {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(model.progress.isEmpty ? BackupCopy.shared.WORKING_DETAIL : model.progress)
                            .font(.system(size: 13)).foregroundStyle(PC.fg1)
                        Text(BackupCopy.shared.WORKING_DETAIL)
                            .font(.system(size: 11)).foregroundStyle(PC.fg3)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.horizontal, 20).padding(.top, 20)
            }

            if !model.message.isEmpty {
                Text(model.message)
                    .font(.system(size: 13)).foregroundStyle(PC.accent)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 20).padding(.top, 16)
            }
            if !model.error.isEmpty {
                Text(model.error)
                    .font(.system(size: 13)).foregroundStyle(PC.error)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 20).padding(.top, 16)
            }

            Color.clear.frame(height: 0)
                .alert(BackupCopy.shared.RESTORE_SUCCEEDED, isPresented: $model.showRestored) {
                    Button(BackupCopy.shared.DONE) { model.finishAfterRestore() }
                } message: {
                    Text(BackupCopy.shared.RESTORE_REOPEN)
                }
        }
        .padding(.bottom, 130)
        .task { model.start() }
        // Choosing where the backup file goes.
        .fileImporter(
            isPresented: $model.showImporter,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                if let url = urls.first { model.pickedImportFile(url) }
            case .failure:
                break
            }
        }
        // Choosing where the backup file goes (Android's CreateDocument).
        .fileExporter(
            isPresented: $model.showExporter,
            document: model.exportDocument,
            contentType: .data,
            defaultFilename: model.exportFileName
        ) { result in
            model.exportFinished(saved: (try? result.get()) != nil)
        }
        // Choose / type a passphrase.
        .sheet(item: $model.passphrasePrompt) { prompt in
            BackupPassphraseSheet(
                prompt: prompt,
                onCancel: { model.cancelPassphrase() }
            ) { text in
                model.submit(passphrase: text)
            }
        }
        // The "are you sure" screen.
        .alert(BackupCopy.shared.CONFIRM_TITLE, isPresented: $model.showConfirm) {
            Button(BackupCopy.shared.KEEP_EVERYTHING, role: .cancel) { model.cancelRestore() }
            Button(BackupCopy.shared.CONFIRM_RESTORE, role: .destructive) { model.confirmRestore() }
        } message: {
            Text(model.confirmBody)
        }
        // Two alerts can't hang off the same view: the restore's "reopen" one
        // rides on its own anchor inside the column.
    }

    private func label(_ t: String) -> some View {
        Text(t.uppercased()).font(.system(size: 11, weight: .bold)).tracking(1.4).foregroundStyle(PC.fg3)
            .padding(.horizontal, 20).padding(.top, 18).padding(.bottom, 8)
    }
}

// MARK: - Model

/// The prompt for a passphrase (the same sheet either way, with the backup
/// side also asking for it twice).
struct BackupPassphrasePrompt: Identifiable {
    let id = UUID()
    let forRestore: Bool
    /// Why the last attempt was refused, when this sheet is a retry. Shown in
    /// the sheet: it covers the tab the error would otherwise appear on.
    var error: String = ""
}

@MainActor @Observable
final class BackupModel {
    private let container = IosContainer.companion.shared
    private var progressWatcher: Cancellable?

    var busy = false
    var progress = ""
    var message = ""
    var error = ""

    var passphrasePrompt: BackupPassphrasePrompt?
    var showImporter = false
    var showExporter = false
    var exportDocument = BackupFileDocument()
    var exportFileName = ""
    var showConfirm = false
    var confirmBody = ""
    var showRestored = false

    private var pendingImportURL: URL?

    /// Start collecting the progress line. Called from the tab's `.task` —
    /// not from `init`, since `SettingsView`'s `@State` initialiser runs again
    /// on every body evaluation and each run would leak a collector.
    func start() {
        guard progressWatcher == nil else { return }
        progressWatcher = FlowWatcher(scope: container.appScope)
            .watch(flow: container.backupProgress) { [weak self] value in
                guard let self else { return }
                Task { @MainActor in self.progress = (value as? String) ?? "" }
            }
    }

    /// Settings closed: stop collecting the progress line. The model itself is
    /// kept by `SettingsView` for as long as Settings lives.
    func stop() {
        progressWatcher?.cancel()
        progressWatcher = nil
    }

    func beginBackup() {
        error = ""
        message = ""
        passphrasePrompt = BackupPassphrasePrompt(forRestore: false)
    }

    /// The passphrase sheet was closed without one: drop the picked file with it.
    func cancelPassphrase() {
        passphrasePrompt = nil
        discardImport()
    }

    func submit(passphrase: String) {
        let prompt = passphrasePrompt
        passphrasePrompt = nil
        if prompt?.forRestore == true {
            openBackup(passphrase: passphrase)
        } else {
            makeBackup(passphrase: passphrase)
        }
    }

    // ── Backing up ──────────────────────────────────────────────────

    private func makeBackup(passphrase: String) {
        busy = true
        exportFileName = container.backupSuggestedFileName()
        Task { @MainActor in
            let outcome: IosBackupExport
            do {
                outcome = try await container.backupExport(passphrase: passphrase)
            } catch {
                busy = false
                self.error = BackupCopy.shared.FILE_WRITE_FAILED
                return
            }
            busy = false
            guard outcome.ok, !outcome.path.isEmpty,
                  let data = try? Data(contentsOf: URL(fileURLWithPath: outcome.path)) else {
                self.error = outcome.error.isEmpty ? BackupCopy.shared.FILE_WRITE_FAILED : outcome.error
                return
            }
            // The staged file in tmp is ours to clean up; the picker gets the
            // bytes, which it writes wherever the person chooses.
            try? FileManager.default.removeItem(atPath: outcome.path)
            exportDocument = BackupFileDocument(data: data)
            showExporter = true
        }
    }

    /// The picker was closed, wherever the file ended up.
    func exportFinished(saved: Bool) {
        showExporter = false
        exportDocument = BackupFileDocument()
        if saved { message = BackupCopy.shared.BACKUP_SAVED }
    }

    // ── Restoring ───────────────────────────────────────────────────

    func pickedImportFile(_ url: URL) {
        // A second pick replaces the first, and neither leaves a copy behind.
        discardImport()
        // The picked file lives outside the sandbox: copy it in while we still
        // have the security-scoped grant, then work from our own copy.
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let destination = FileManager.default.temporaryDirectory
            .appendingPathComponent("import-\(UUID().uuidString).\(BackupFormat.shared.FILE_EXTENSION)")
        do {
            if FileManager.default.fileExists(atPath: destination.path) {
                try FileManager.default.removeItem(at: destination)
            }
            try FileManager.default.copyItem(at: url, to: destination)
        } catch {
            self.error = BackupCopy.shared.FILE_READ_FAILED
            return
        }
        pendingImportURL = destination
        error = ""
        message = ""
        passphrasePrompt = BackupPassphrasePrompt(forRestore: true)
    }

    private func openBackup(passphrase: String) {
        guard let url = pendingImportURL else { return }
        busy = true
        Task { @MainActor in
            let summary: IosBackupSummary
            do {
                summary = try await container.backupOpen(path: url.path, passphrase: passphrase)
            } catch {
                busy = false
                self.error = BackupCopy.shared.UNREADABLE
                discardImport()
                return
            }
            busy = false
            if summary.ok {
                confirmBody = summary.body
                showConfirm = true
            } else {
                // A wrong passphrase keeps the file: ask again rather than
                // making the person pick it a second time, and say why in
                // that sheet (not on the tab behind it).
                if summary.retryPassphrase {
                    passphrasePrompt = BackupPassphrasePrompt(
                        forRestore: true,
                        error: summary.error,
                    )
                } else {
                    error = summary.error.isEmpty ? BackupCopy.shared.UNREADABLE : summary.error
                    discardImport()
                }
            }
        }
    }

    func cancelRestore() {
        showConfirm = false
        discardImport()
    }

    func confirmRestore() {
        showConfirm = false
        // The queue and the engine are this process's memory of the library
        // being replaced, and the coordinator keeps saving them: empty them
        // before the swap or they come back over the restored rows.
        AppPlayback.shared.coordinator.stopAndClear()
        AppPlayback.shared.coordinator.clearQueue()
        busy = true
        Task { @MainActor in
            let result: IosBackupResult
            do {
                result = try await container.backupRestore()
            } catch {
                busy = false
                self.error = BackupCopy.shared.UNREADABLE
                discardImport()
                return
            }
            busy = false
            if result.ok {
                // This shell's own caches are derived from the library the
                // restore replaced: the in-memory resolver cache rewrites its
                // blob on the next save, so it must be emptied, not just deleted.
                IosTrackResolverCache.shared.resetAll()
                Self.clearImageCaches()
                message = result.message
                showRestored = true
            } else {
                error = result.error.isEmpty ? BackupCopy.shared.UNREADABLE : result.error
            }
            discardImport()
        }
    }

    func finishAfterRestore() {
        showRestored = false
        // Nothing else is safe to do in this process; the tab is left saying
        // what to do. (iOS has no sanctioned way for an app to restart itself.)
    }

    /// Drops the cached cover art the restored library has never shown.
    private static func clearImageCaches() {
        let dirs = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)
        guard let caches = dirs.first else { return }
        for name in ["imgcache", "localart"] {
            try? FileManager.default.removeItem(at: caches.appendingPathComponent(name, isDirectory: true))
        }
    }

    private func discardImport() {
        container.backupDiscardPending()
        if let url = pendingImportURL { try? FileManager.default.removeItem(at: url) }
        pendingImportURL = nil
    }
}

// MARK: - Passphrase sheet

struct BackupPassphraseSheet: View {
    let prompt: BackupPassphrasePrompt
    let onCancel: () -> Void
    let onSubmit: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var passphrase = ""
    @State private var confirmation = ""

    private var isBackup: Bool { !prompt.forRestore }
    private var tooShort: Bool {
        !passphrase.isEmpty && !BackupCopy.shared.canUsePassphrase(passphrase: passphrase)
    }
    private var mismatch: Bool {
        isBackup && !confirmation.isEmpty && confirmation != passphrase
    }
    private var canSubmit: Bool {
        BackupCopy.shared.canUsePassphrase(passphrase: passphrase) && (!isBackup || confirmation == passphrase)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    SecureField(BackupCopy.shared.PASSPHRASE_FIELD, text: $passphrase)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                    if isBackup {
                        SecureField(BackupCopy.shared.PASSPHRASE_CONFIRM_FIELD, text: $confirmation)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                    }
                } footer: {
                    Text(isBackup ? BackupCopy.shared.PASSPHRASE_DETAIL : BackupCopy.shared.PASSPHRASE_OPEN_DETAIL)
                }
                if !prompt.error.isEmpty {
                    Section {
                        Text(prompt.error).font(.system(size: 13)).foregroundStyle(PC.error)
                    }
                }
                if tooShort || mismatch {
                    Section {
                        Text(tooShort ? BackupCopy.shared.PASSPHRASE_TOO_SHORT : BackupCopy.shared.PASSPHRASE_MISMATCH)
                            .font(.system(size: 13)).foregroundStyle(PC.error)
                    }
                }
            }
            .navigationTitle(isBackup ? BackupCopy.shared.PASSPHRASE_TITLE : BackupCopy.shared.PASSPHRASE_OPEN_TITLE)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(BackupCopy.shared.CANCEL) {
                        onCancel()
                        dismiss()
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(isBackup ? BackupCopy.shared.PASSPHRASE_CONTINUE : BackupCopy.shared.PASSPHRASE_OPEN_BUTTON) {
                        onSubmit(passphrase)
                        dismiss()
                    }
                    .disabled(!canSubmit)
                }
            }
        }
        .presentationDetents([.medium])
        .interactiveDismissDisabled()
    }
}

// MARK: - After a restore

/// Blocks the app once a restore has landed.
///
/// The restored data is on disk, but this process still holds the old library
/// (the playback engine's track, every repository's lists, the plug-in
/// manager's configs) and its background work would write that back over it.
/// Android restarts itself; iOS has no sanctioned way to do that, so it shows
/// this and asks — and `RootView`'s periodic work stops while it's up.
struct BackupRestoreCompleteCover: View {
    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "checkmark.circle")
                .font(.system(size: 44, weight: .light))
                .foregroundStyle(PC.accent)
            Text(BackupCopy.shared.RESTORE_SUCCEEDED)
                .font(.system(size: 19, weight: .semibold))
                .foregroundStyle(PC.fg1)
            Text(BackupCopy.shared.RESTORE_REOPEN)
                .font(.system(size: 14))
                .foregroundStyle(PC.fg2)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 36)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(PC.bgPrimary.ignoresSafeArea())
        .interactiveDismissDisabled()
    }
}

// MARK: - The backup file, for the system save picker

/// The bytes of a backup, so `.fileExporter` can write them where the person
/// chooses. The file itself is opaque — encrypted and compressed.
struct BackupFileDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }

    var data: Data

    init(data: Data = Data()) { self.data = data }

    init(configuration: ReadConfiguration) throws {
        data = configuration.file.regularFileContents ?? Data()
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

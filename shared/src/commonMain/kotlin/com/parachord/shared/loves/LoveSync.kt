package com.parachord.shared.loves

import com.parachord.shared.settings.SettingsStore
import com.parachord.shared.sync.COLLECTION_SYNC_PROVIDERS
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow

/**
 * Loves in sync (#861 step 3, desktop's `loveSyncRows`, parachord#1445). Every love
 * provider with its push switch and whether it can push. One with library sync
 * (ListenBrainz) gets a "Loved tracks" switch in its "Configure what syncs" sheet;
 * one without (Last.fm, a server's stars) gets a loves-only row in the Collection's
 * Sync picker. Both are the plug-in's "Push loves to X", never a second setting.
 *
 * Desktop also pauses a service's loves while its sync is paused from the Sync menu
 * (`lovesPausedBySync`). Mobile has no paused sync: turning a service's sync off
 * stops it, and a stopped sync ends library sync, not loves (desktop's rule too),
 * so loves never pause here.
 */
data class LoveSyncRow(
    val id: String,
    val name: String,
    /** The menu row's label: "Last.fm loves", in the verb's words. */
    val menuLabel: String,
    /** The switch's accessibility label: "Push loves to Last.fm". */
    val toggleLabel: String,
    val signedIn: Boolean,
    val pushOn: Boolean,
    /** What the menu row says beside its switch when it can't push ("Signed out", "Not set up"). */
    val offLabel: String,
    /** The sheet switch's label: "Loved tracks". */
    val sheetLabel: String,
    /** The sheet switch's line: the provider's hint signed out, else "Love it on X when you love it here". */
    val sheetHint: String,
) {
    /** The switch reads on only while it can push; the saved choice is kept either way. */
    val checked: Boolean get() = signedIn && pushOn

    /** The menu row's trailing text, null while it can push. */
    val trailing: String? get() = if (signedIn) null else offLabel
}

/** [provider]'s sync row from its [state] and push setting. */
fun loveSyncRow(provider: LoveProvider, state: LoveRowState, pushOn: Boolean): LoveSyncRow {
    val w = loveWords(provider.loves.verb)
    val noun = w.tracksNoun
    return LoveSyncRow(
        id = provider.id,
        name = provider.name,
        menuLabel = "${provider.name} ${w.plural}",
        toggleLabel = "Push ${w.plural} to ${provider.name}",
        signedIn = state.signedIn,
        pushOn = pushOn,
        offLabel = state.offLabel,
        sheetLabel = noun.replaceFirstChar { it.uppercase() },
        sheetHint = if (state.signedIn) "${w.verb} it on ${provider.name} when you love it here" else state.signedOutHint,
    )
}

/** The ids with library sync of their own: their loves switch is in their sync sheet. */
val LIBRARY_SYNC_IDS: Set<String> = COLLECTION_SYNC_PROVIDERS.map { it.first }.toSet()

/** The Sync picker's loves-only rows: every provider without library sync, in provider order. */
fun loveSyncMenuRows(rows: List<LoveSyncRow>): List<LoveSyncRow> = rows.filter { it.id !in LIBRARY_SYNC_IDS }

/** The love row a sync sheet shows for [providerId], null when it isn't a love provider. */
fun loveSyncSheetRow(rows: List<LoveSyncRow>, providerId: String): LoveSyncRow? =
    rows.firstOrNull { it.id == providerId && it.id in LIBRARY_SYNC_IDS }

/** Every provider's sync row, as push settings, accounts and plug-ins change. */
fun LovesService.syncRowsFlow(settingsStore: SettingsStore, accountChanges: Flow<Any?>): Flow<List<LoveSyncRow>> =
    combine(settingsStore.getLovePushEnabledFlow(), accountChanges, rowsRefresh) { enabled, _, _ -> enabled }
        .let { enabledFlow ->
            flow {
                enabledFlow.collect { enabled ->
                    emit(providers.map { p -> loveSyncRow(p, p.rowState(), enabled[p.id] == true) })
                }
            }
        }

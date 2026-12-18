package com.parachord.shared.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * One of a plug-in's own on/off options, from its manifest's
 * `settings.switches` (desktop `plugin-extras.js` → `PluginSwitches`, #992):
 * Subsonic's "Report plays to your server" (`reportPlays`) and "Send the
 * password itself" (`sendPassword`). Drawn by the label and hint the manifest
 * gives, with no per-plug-in copy.
 */
@Serializable
data class PluginSwitchDef(
    val key: String,
    val label: String,
    val hint: String,
    /** On until the user saves a value; off unless the manifest says `true`. */
    val default: Boolean,
)

/** One switch row as a settings sheet draws it: its words and whether it's on. */
data class PluginSwitchRowState(
    val key: String,
    val label: String,
    val hint: String,
    val on: Boolean,
)

/**
 * The rules for a plug-in's `settings.switches`, shared by both apps. A
 * switch's value is saved in the plug-in's config as a JSON boolean
 * (`config[key] = true | false`, desktop's `meta_service_configs[id][key]`),
 * because the plug-in checks `config.sendPassword === true`: a string
 * `"true"` would read as off.
 *
 * The rows go after the plug-in's account and its keys, before its loves and
 * other settings, nested, and only while the plug-in is on. Any plug-in that
 * declares `settings.switches` gets them: route by the field, never by id.
 */
object PluginSwitches {

    /**
     * Desktop's `switchesOf`: the manifest's switches in manifest order. Not an
     * object (missing, an array, a string) → none; an entry with no label, or a
     * blank one, is dropped.
     */
    fun parse(switches: JsonElement?): List<PluginSwitchDef> {
        val obj = switches as? JsonObject ?: return emptyList()
        return obj.mapNotNull { (key, value) ->
            val sw = value as? JsonObject ?: return@mapNotNull null
            val label = (sw["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            if (label.isNullOrEmpty()) return@mapNotNull null
            PluginSwitchDef(
                key = key,
                label = label,
                hint = (sw["hint"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty(),
                default = (sw["default"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true,
            )
        }
    }

    /**
     * Desktop's `switchOn`: the saved value when it's a real boolean, else the
     * manifest's default (off unless `true`). A string `"true"` is not saved
     * by this app and reads as unsaved.
     */
    fun isOn(def: PluginSwitchDef, saved: JsonObject?): Boolean {
        val value = saved?.get(def.key) as? JsonPrimitive
        return value?.takeIf { !it.isString }?.booleanOrNull ?: def.default
    }

    /** The rows a sheet draws for [switches], read against the plug-in's saved config. */
    fun rows(switches: List<PluginSwitchDef>, saved: JsonObject?): List<PluginSwitchRowState> =
        switches.map { PluginSwitchRowState(it.key, it.label, it.hint, isOn(it, saved)) }
}

package com.izzy2lost.neonsaturn

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import java.io.File

data class StoredLaunchSelection(
    val iplPath: String? = null,
    val cdbPath: String? = null,
    val discPath: String? = null,
    val gamesFolderUri: String? = null
)

class BootstrapStore(context: Context) {
    private val preferences =
        context.getSharedPreferences("neonsaturn.bootstrap", Context.MODE_PRIVATE)

    fun load(): StoredLaunchSelection =
        StoredLaunchSelection(
            iplPath = preferences.getString(KEY_IPL_PATH, null),
            cdbPath = preferences.getString(KEY_CDB_PATH, null),
            discPath = preferences.getString(KEY_DISC_PATH, null),
            gamesFolderUri = preferences.getString(KEY_GAMES_FOLDER_URI, null)
        )

    fun save(selection: StoredLaunchSelection) {
        preferences.edit()
            .putString(KEY_IPL_PATH, selection.iplPath)
            .putString(KEY_CDB_PATH, selection.cdbPath)
            .putString(KEY_DISC_PATH, selection.discPath)
            .putString(KEY_GAMES_FOLDER_URI, selection.gamesFolderUri)
            .apply()
    }

    fun saveIpl(path: String?) {
        preferences.edit().putString(KEY_IPL_PATH, path).apply()
    }

    fun saveCdb(path: String?) {
        preferences.edit().putString(KEY_CDB_PATH, path).apply()
    }

    fun saveDisc(path: String?) {
        preferences.edit().putString(KEY_DISC_PATH, path).apply()
    }

    fun saveGamesFolderUri(uri: String?) {
        preferences.edit().putString(KEY_GAMES_FOLDER_URI, uri).apply()
    }

    fun clearSetup() {
        preferences.edit()
            .remove(KEY_IPL_PATH)
            .remove(KEY_GAMES_FOLDER_URI)
            .apply()
    }

    fun saveAspectRatio(value: String) {
        preferences.edit().putString(KEY_ASPECT_RATIO, value).apply()
    }

    fun loadAspectRatio(): String =
        preferences.getString(KEY_ASPECT_RATIO, ASPECT_4_3) ?: ASPECT_4_3

    fun saveTextureFilter(value: String) {
        preferences.edit().putString(KEY_TEXTURE_FILTER, value).apply()
    }

    fun loadTextureFilter(): String =
        preferences.getString(KEY_TEXTURE_FILTER, FILTER_NEAREST) ?: FILTER_NEAREST

    fun saveUpscaleFilter(value: Int) {
        preferences.edit().putInt(KEY_UPSCALE_FILTER, value.coerceIn(UPSCALE_OFF, UPSCALE_XBRZ_6X)).apply()
    }

    /**
     * Edge-aware upscaling filter applied to the finished frame. This is a display filter,
     * not an internal render resolution (see [loadResolutionScale]); it can't add real 3D
     * detail and is skipped when the GPU renderer runs above native resolution.
     */
    fun loadUpscaleFilter(): Int =
        preferences.getInt(KEY_UPSCALE_FILTER, UPSCALE_OFF)
            .coerceIn(UPSCALE_OFF, UPSCALE_XBRZ_6X)

    fun saveResolutionScale(value: Int) {
        preferences.edit().putInt(KEY_RESOLUTION_SCALE, value.coerceIn(RESOLUTION_SOFTWARE, RESOLUTION_MAX)).apply()
    }

    /**
     * Renderer and internal resolution: [RESOLUTION_SOFTWARE] selects the software renderer,
     * 1 to [RESOLUTION_MAX] select the Vulkan renderer at that multiple of the native resolution.
     */
    fun loadResolutionScale(): Int =
        preferences.getInt(KEY_RESOLUTION_SCALE, RESOLUTION_SOFTWARE)
            .coerceIn(RESOLUTION_SOFTWARE, RESOLUTION_MAX)

    fun saveDeinterlaceEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_DEINTERLACE_ENABLED, enabled).apply()
    }

    fun loadDeinterlaceEnabled(): Boolean =
        preferences.getBoolean(KEY_DEINTERLACE_ENABLED, false)

    fun saveTransparentMeshesEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_TRANSPARENT_MESHES_ENABLED, enabled).apply()
    }

    fun loadTransparentMeshesEnabled(): Boolean =
        preferences.getBoolean(KEY_TRANSPARENT_MESHES_ENABLED, false)

    fun saveRewindEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_REWIND_ENABLED, enabled).apply()
    }

    /**
     * Whether the emulator records a rewind timeline. Capturing costs a save state every
     * frame plus the memory to retain a few seconds of them, so it is off by default and
     * the on-screen rewind button stays hidden until it is turned on.
     */
    fun loadRewindEnabled(): Boolean =
        preferences.getBoolean(KEY_REWIND_ENABLED, false)

    fun saveCartridge(cartridge: String) {
        preferences.edit().putString(KEY_CARTRIDGE, cartridge).apply()
    }

    /**
     * Expansion cartridge slot. [CARTRIDGE_AUTO] inserts whatever the game database says a game needs (the SNK
     * fighters need the 1 MB RAM cart to boot); the others force one cart for every game.
     */
    fun loadCartridge(): String =
        when (val value = preferences.getString(KEY_CARTRIDGE, CARTRIDGE_AUTO)) {
            CARTRIDGE_NONE, CARTRIDGE_DRAM_8MBIT, CARTRIDGE_DRAM_32MBIT -> value
            else -> CARTRIDGE_AUTO
        }

    fun saveThemeMode(mode: Int) {
        preferences.edit().putInt(KEY_THEME_MODE, mode).apply()
    }

    /** Defaults to dark: the library's starfield is a dark surface, so dark suits the app. */
    fun loadThemeMode(): Int =
        preferences.getInt(KEY_THEME_MODE, THEME_DARK)

    fun saveLibraryViewMode(mode: Int) {
        preferences.edit().putInt(KEY_LIBRARY_VIEW_MODE, mode).apply()
    }

    fun loadLibraryViewMode(): Int =
        preferences.getInt(KEY_LIBRARY_VIEW_MODE, VIEW_MODE_LIST)

    fun saveTouchControlsEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_TOUCH_CONTROLS_ENABLED, enabled).apply()
    }

    fun loadTouchControlsEnabled(): Boolean =
        preferences.getBoolean(KEY_TOUCH_CONTROLS_ENABLED, true)

    fun saveControllerMapping(mapping: ControllerMapping) {
        preferences.edit().putString(KEY_CONTROLLER_MAPPING, mapping.encode()).apply()
    }

    fun loadControllerMapping(): ControllerMapping =
        ControllerMapping.decode(preferences.getString(KEY_CONTROLLER_MAPPING, null))

    /** Port 1 controller: true plugs in the 3D Control Pad (analog), false the standard Control Pad. */
    fun saveAnalogPadEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_ANALOG_PAD_ENABLED, enabled).apply()
    }

    fun loadAnalogPadEnabled(): Boolean =
        preferences.getBoolean(KEY_ANALOG_PAD_ENABLED, true)

    fun loadTouchControlsLayout(): TouchControlsLayout =
        loadTouchControlsLayoutWithDefaults(KEY_TOUCH_CONTROLS_POSITION_PREFIX, TouchControlsLayout.DEFAULT)

    fun saveTouchControlsLayout(layout: TouchControlsLayout) {
        saveTouchControlsLayoutWithPrefix(KEY_TOUCH_CONTROLS_POSITION_PREFIX, layout)
    }

    fun resetTouchControlsLayout() {
        resetTouchControlsLayoutWithPrefix(KEY_TOUCH_CONTROLS_POSITION_PREFIX)
    }

    fun loadTouchControlsLayoutPortrait(): TouchControlsLayout =
        loadTouchControlsLayoutWithDefaults(KEY_TOUCH_CONTROLS_PORTRAIT_PREFIX, TouchControlsLayout.DEFAULT_PORTRAIT)

    fun saveTouchControlsLayoutPortrait(layout: TouchControlsLayout) {
        saveTouchControlsLayoutWithPrefix(KEY_TOUCH_CONTROLS_PORTRAIT_PREFIX, layout)
    }

    fun resetTouchControlsLayoutPortrait() {
        resetTouchControlsLayoutWithPrefix(KEY_TOUCH_CONTROLS_PORTRAIT_PREFIX)
    }

    private fun loadTouchControlsLayoutWithDefaults(prefix: String, defaults: TouchControlsLayout): TouchControlsLayout =
        TouchControlsLayout(
            placements = TouchControlId.values().associateWith { controlId ->
                val defaultPlacement = defaults.placementFor(controlId)
                TouchControlPlacement(
                    x = preferences.getFloat("${prefix}${controlId.preferenceKey}_x", defaultPlacement.x),
                    y = preferences.getFloat("${prefix}${controlId.preferenceKey}_y", defaultPlacement.y),
                    scale = TouchControlsLayout.clampScale(
                        preferences.getFloat("${prefix}${controlId.preferenceKey}_scale", defaultPlacement.scale)
                    ),
                )
            },
            globalScale = TouchControlsLayout.clampScale(
                preferences.getFloat("${prefix}global_scale", defaults.globalScale)
            ),
        )

    private fun saveTouchControlsLayoutWithPrefix(prefix: String, layout: TouchControlsLayout) {
        preferences.edit().apply {
            TouchControlId.values().forEach { controlId ->
                val placement = layout.placementFor(controlId)
                putFloat("${prefix}${controlId.preferenceKey}_x", placement.x)
                putFloat("${prefix}${controlId.preferenceKey}_y", placement.y)
                putFloat("${prefix}${controlId.preferenceKey}_scale", placement.scale)
            }
            putFloat("${prefix}global_scale", layout.globalScale)
        }.apply()
    }

    private fun resetTouchControlsLayoutWithPrefix(prefix: String) {
        preferences.edit().apply {
            TouchControlId.values().forEach { controlId ->
                remove("${prefix}${controlId.preferenceKey}_x")
                remove("${prefix}${controlId.preferenceKey}_y")
                remove("${prefix}${controlId.preferenceKey}_scale")
            }
            remove("${prefix}global_scale")
        }.apply()
    }

    fun migratePaths(fromRoot: File, toRoot: File) {
        val current = load()
        val migrated = StoredLaunchSelection(
            iplPath = remapIfUnderRoot(current.iplPath, fromRoot, toRoot),
            cdbPath = remapIfUnderRoot(current.cdbPath, fromRoot, toRoot),
            discPath = remapIfUnderRoot(current.discPath, fromRoot, toRoot)
        )
        if (migrated != current) {
            save(migrated)
        }
    }

    private fun remapIfUnderRoot(path: String?, fromRoot: File, toRoot: File): String? {
        path ?: return null
        val relativePath = runCatching {
            File(path).relativeTo(fromRoot).path
        }.getOrNull() ?: return path
        return File(toRoot, relativePath).absolutePath
    }

    companion object {
        const val THEME_SYSTEM = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2

        /** Maps a stored [THEME_SYSTEM]/[THEME_LIGHT]/[THEME_DARK] to an AppCompat night mode. */
        fun nightModeFor(themeMode: Int): Int =
            when (themeMode) {
                THEME_SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_YES
            }

        const val ASPECT_4_3 = "4:3"
        const val ASPECT_16_9 = "16:9"
        const val ASPECT_STRETCH = "stretch"

        const val FILTER_NEAREST = "nearest"
        const val FILTER_BILINEAR = "bilinear"

        const val UPSCALE_OFF = 0
        const val UPSCALE_XBRZ_6X = 1

        const val RESOLUTION_SOFTWARE = 0
        const val RESOLUTION_MAX = 8

        private const val KEY_IPL_PATH = "ipl_path"
        private const val KEY_CDB_PATH = "cdb_path"
        private const val KEY_DISC_PATH = "disc_path"
        private const val KEY_GAMES_FOLDER_URI = "games_folder_uri"
        private const val KEY_ASPECT_RATIO = "aspect_ratio"
        private const val KEY_TEXTURE_FILTER = "texture_filter"
        private const val KEY_UPSCALE_FILTER = "upscale_filter"
        private const val KEY_RESOLUTION_SCALE = "resolution_scale"
        private const val KEY_DEINTERLACE_ENABLED = "deinterlace_enabled"
        private const val KEY_TRANSPARENT_MESHES_ENABLED = "transparent_meshes_enabled"
        private const val KEY_REWIND_ENABLED = "rewind_enabled"
        private const val KEY_CARTRIDGE = "expansion_cartridge"

        const val CARTRIDGE_AUTO = "auto"
        const val CARTRIDGE_NONE = "none"
        const val CARTRIDGE_DRAM_8MBIT = "dram8"
        const val CARTRIDGE_DRAM_32MBIT = "dram32"
        private const val KEY_THEME_MODE = "theme_mode"
        const val VIEW_MODE_LIST = 0
        const val VIEW_MODE_NA_COVERS = 1
        const val VIEW_MODE_JAPAN_COVERS = 2

        private const val KEY_LIBRARY_VIEW_MODE = "library_view_mode"
        private const val KEY_TOUCH_CONTROLS_ENABLED = "touch_controls_enabled"
        private const val KEY_CONTROLLER_MAPPING = "controller_mapping"
        private const val KEY_ANALOG_PAD_ENABLED = "analog_pad_enabled"
        private const val KEY_TOUCH_CONTROLS_POSITION_PREFIX = "touch_controls_position_"
        private const val KEY_TOUCH_CONTROLS_PORTRAIT_PREFIX = "touch_controls_portrait_position_"
    }
}

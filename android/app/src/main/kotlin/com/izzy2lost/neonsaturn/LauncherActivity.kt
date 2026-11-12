package com.izzy2lost.neonsaturn

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SnapHelper
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

class LauncherActivity : AppCompatActivity() {
    private lateinit var store: BootstrapStore
    private lateinit var importer: ContentImporter
    private lateinit var paths: NeonSaturnPaths
    private lateinit var libraryAdapter: GameLibraryAdapter

    private lateinit var wizardContainer: android.view.View
    private lateinit var libraryContainer: android.view.View
    private lateinit var librarySettingsButton: ImageButton
    private lateinit var iplValueText: TextView
    private lateinit var gamesFolderValueText: TextView
    private lateinit var emptyLibraryText: TextView
    private lateinit var libraryProgressIndicator: LinearProgressIndicator
    private lateinit var libraryRecyclerView: RecyclerView
    private lateinit var viewModeToggleButton: ImageButton
    private lateinit var starfieldView: StarfieldView

    private var currentGamesFolderUri: String? = null
    private var currentLibraryEntries: List<GameLibraryEntry> = emptyList()
    private var libraryScanGeneration = 0
    private var librarySettingsDialog: AlertDialog? = null
    /* Updates the open Settings dialog's CD Block row after an import. */
    private var refreshCdbSettingsRow: ((String?) -> Unit)? = null
    /* Updates the open Settings dialog's BIOS list after an import. */
    private var refreshBiosSettingsRow: (() -> Unit)? = null
    private var launchInProgress = false

    private var currentViewMode = BootstrapStore.VIEW_MODE_LIST
    private var coverFlowAdapter: CoverFlowAdapter? = null
    private val coverFlowTransformer = CoverFlowScrollTransformer()
    private var snapHelper: SnapHelper? = null

    // Several BIOS files can be imported; the emulator picks the one for each disc's region
    private val importIplLauncher = registerForActivityResult(OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) importBiosFiles(uris)
    }

    private val importCdbLauncher = registerForActivityResult(OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        importDocument(uri, ContentBucket.CDB) { file -> store.saveCdb(file.absolutePath) }
    }

    private val gamesFolderLauncher = registerForActivityResult(OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            store.saveGamesFolderUri(uri.toString())
        }.onFailure { error ->
            Toast.makeText(
                this,
                "Unable to use that games folder: ${error.message ?: error::class.java.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }.onSuccess {
            refreshUi(forceRescan = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_launcher)

        store = BootstrapStore(this)
        paths = applicationContext.neonSaturnPaths()
        migrateLegacyStorageIfNeeded()
        paths.ensureAll()
        importer = ContentImporter(this, paths)

        libraryAdapter = GameLibraryAdapter(::launchGame)

        wizardContainer = findViewById(R.id.wizardContainer)
        libraryContainer = findViewById(R.id.libraryContainer)
        librarySettingsButton = findViewById(R.id.librarySettingsButton)
        iplValueText = findViewById(R.id.iplValueText)
        gamesFolderValueText = findViewById(R.id.gamesFolderValueText)
        emptyLibraryText = findViewById(R.id.emptyLibraryText)
        libraryProgressIndicator = findViewById(R.id.libraryProgressIndicator)
        libraryRecyclerView = findViewById(R.id.libraryRecyclerView)
        viewModeToggleButton = findViewById(R.id.viewModeToggleButton)
        starfieldView = findViewById(R.id.starfieldView)

        currentViewMode = store.loadLibraryViewMode()
        applyToggleIcon(currentViewMode)
        applyViewMode(currentViewMode)

        viewModeToggleButton.setOnClickListener {
            val next = when (currentViewMode) {
                BootstrapStore.VIEW_MODE_LIST       -> BootstrapStore.VIEW_MODE_NA_COVERS
                BootstrapStore.VIEW_MODE_NA_COVERS  -> BootstrapStore.VIEW_MODE_JAPAN_COVERS
                else                               -> BootstrapStore.VIEW_MODE_LIST
            }
            currentViewMode = next
            store.saveLibraryViewMode(next)
            applyToggleIcon(next)
            applyViewMode(next)
        }

        findViewById<TextView>(R.id.storageHintText).text =
            getString(R.string.storage_hint, paths.root.absolutePath)

        findViewById<MaterialButton>(R.id.importIplButton).setOnClickListener {
            importIplLauncher.launch(arrayOf("*/*"))
        }
        findViewById<MaterialButton>(R.id.chooseGamesFolderButton).setOnClickListener {
            gamesFolderLauncher.launch(null)
        }
        librarySettingsButton.setOnClickListener {
            showLibrarySettingsDialog()
        }

        // Adjust header padding dynamically for status bar height and camera cutout.
        val headerContainer = findViewById<android.view.View>(R.id.headerContainer)
        val headerBasePaddingStart = headerContainer.paddingStart
        val headerBasePaddingTop = headerContainer.paddingTop
        val headerBasePaddingEnd = headerContainer.paddingEnd
        ViewCompat.setOnApplyWindowInsetsListener(headerContainer) { v, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePaddingRelative(
                start = headerBasePaddingStart + systemBars.left,
                top = headerBasePaddingTop + systemBars.top,
                end = headerBasePaddingEnd + systemBars.right
            )
            insets
        }

        // Adjust bottom padding of scrollable containers for the navigation bar.
        val wizardBasePaddingBottom = wizardContainer.paddingBottom
        val libraryBasePaddingBottom = libraryContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(wizardContainer) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.updatePadding(bottom = wizardBasePaddingBottom + bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(libraryContainer) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.updatePadding(bottom = libraryBasePaddingBottom + bottom)
            insets
        }

        refreshUi(forceRescan = true)
    }

    override fun onResume() {
        super.onResume()
        starfieldView.resume()
        refreshUi(forceRescan = false)
    }

    override fun onPause() {
        starfieldView.pause()
        librarySettingsDialog?.dismiss()
        super.onPause()
    }

    /**
     * The launcher theme leaves the system bars transparent so whatever is behind them
     * shows through. That is the always-dark starfield once the library is up, and the
     * theme's own background during the setup wizard - so the bar icons follow whichever
     * is actually on screen.
     */
    private fun applySystemBarAppearance(overStarfield: Boolean) {
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val lightBars = !overStarfield && !nightMode
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
    }

    private fun importDocument(
        uri: Uri,
        bucket: ContentBucket,
        onStored: (File) -> Unit
    ) {
        runCatching {
            importer.importDocument(uri, bucket)
        }.onSuccess { file ->
            onStored(file)
            refreshUi(forceRescan = false)
        }.onFailure { error ->
            Toast.makeText(
                this,
                "Import failed: ${error.message ?: error::class.java.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun importBiosFiles(uris: List<Uri>) {
        val imported = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        for (uri in uris) {
            val file = runCatching { importer.importDocument(uri, ContentBucket.IPL) }.getOrElse { error ->
                skipped += error.message ?: error::class.java.simpleName
                continue
            }
            when {
                file.length() != BiosIdentifier.IPL_SIZE -> {
                    file.delete()
                    skipped += getString(R.string.bios_import_wrong_size, file.name)
                }
                BiosIdentifier.isDuplicate(file, paths.iplDir) -> {
                    file.delete()
                    skipped += getString(R.string.bios_import_duplicate, file.name)
                }
                else -> {
                    imported += BiosIdentifier.label(this, BiosIdentifier.identify(file))
                    if (store.load().iplPath?.let { File(it).isFile } != true) {
                        store.saveIpl(file.absolutePath)
                    }
                }
            }
        }

        val message = buildList {
            if (imported.isNotEmpty()) add(getString(R.string.bios_imported, imported.joinToString(", ")))
            addAll(skipped)
        }.joinToString("\n")
        if (message.isNotEmpty()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        refreshUi(forceRescan = false)
        refreshBiosSettingsRow?.invoke()
    }

    private fun refreshUi(forceRescan: Boolean) {
        val selection = resolveSelection()
        val gamesFolderUri = selection.gamesFolderUri
        val setupComplete = selection.iplPath != null && gamesFolderUri != null

        iplValueText.text = BiosIdentifier.summary(this, paths.iplDir) ?: getString(R.string.not_set)
        refreshCdbSettingsRow?.invoke(selection.cdbPath)
        val folderLabel = gamesFolderUri?.let(::folderLabel) ?: getString(R.string.not_set)
        gamesFolderValueText.text = folderLabel

        wizardContainer.isVisible = !setupComplete
        libraryContainer.isVisible = setupComplete
        librarySettingsButton.isVisible = setupComplete
        viewModeToggleButton.isVisible = setupComplete
        // The setup wizard keeps the plain background; the starfield is the library's.
        starfieldView.isVisible = setupComplete
        applySystemBarAppearance(overStarfield = setupComplete)

        if (!setupComplete) {
            librarySettingsDialog?.dismiss()
            currentGamesFolderUri = null
            currentLibraryEntries = emptyList()
            libraryAdapter.submitList(emptyList())
            emptyLibraryText.isVisible = false
            setLibraryLoading(false)
            return
        }

        if (forceRescan || currentGamesFolderUri != gamesFolderUri || currentLibraryEntries.isEmpty()) {
            refreshLibrary(requireNotNull(gamesFolderUri))
        }
    }

    private fun showLibrarySettingsDialog() {
        if (!libraryContainer.isVisible || isFinishing || isDestroyed || librarySettingsDialog?.isShowing == true) {
            return
        }

        val content = LayoutInflater.from(this).inflate(R.layout.dialog_library_settings, null, false)

        // Theme chips
        val themeGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.themeChipGroup)
        when (store.loadThemeMode()) {
            BootstrapStore.THEME_SYSTEM -> themeGroup.check(R.id.themeChipSystem)
            BootstrapStore.THEME_LIGHT -> themeGroup.check(R.id.themeChipLight)
            else -> themeGroup.check(R.id.themeChipDark)
        }
        themeGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.themeChipSystem -> BootstrapStore.THEME_SYSTEM
                R.id.themeChipLight -> BootstrapStore.THEME_LIGHT
                else -> BootstrapStore.THEME_DARK
            }
            if (value != store.loadThemeMode()) {
                store.saveThemeMode(value)
                // Switching modes recreates the activity, so close the dialog first rather
                // than leaving its window attached to the outgoing one.
                librarySettingsDialog?.dismiss()
                androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                    BootstrapStore.nightModeFor(value)
                )
            }
        }

        // Aspect ratio chips
        val aspectGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.aspectRatioChipGroup)
        when (store.loadAspectRatio()) {
            BootstrapStore.ASPECT_16_9 -> aspectGroup.check(R.id.aspectChip16x9)
            BootstrapStore.ASPECT_STRETCH -> aspectGroup.check(R.id.aspectChipStretch)
            else -> aspectGroup.check(R.id.aspectChip4x3)
        }
        aspectGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.aspectChip16x9 -> BootstrapStore.ASPECT_16_9
                R.id.aspectChipStretch -> BootstrapStore.ASPECT_STRETCH
                else -> BootstrapStore.ASPECT_4_3
            }
            store.saveAspectRatio(value)
        }

        // Texture filter chips
        val filterGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.textureFilterChipGroup)
        when (store.loadTextureFilter()) {
            BootstrapStore.FILTER_BILINEAR -> filterGroup.check(R.id.filterChipSmooth)
            else -> filterGroup.check(R.id.filterChipSharp)
        }
        filterGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.filterChipSmooth -> BootstrapStore.FILTER_BILINEAR
                else -> BootstrapStore.FILTER_NEAREST
            }
            store.saveTextureFilter(value)
        }

        // Renderer and internal resolution chips
        val resolutionChips = listOf(
            BootstrapStore.RESOLUTION_SOFTWARE to R.id.resolutionChipSoftware,
            1 to R.id.resolutionChipGpu1x,
            2 to R.id.resolutionChipGpu2x,
            3 to R.id.resolutionChipGpu3x,
            4 to R.id.resolutionChipGpu4x,
            6 to R.id.resolutionChipGpu6x,
            8 to R.id.resolutionChipGpu8x
        )
        val resolutionGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.resolutionChipGroup)
        val savedResolution = store.loadResolutionScale()
        resolutionGroup.check(
            (resolutionChips.lastOrNull { it.first <= savedResolution } ?: resolutionChips.first()).second
        )
        resolutionGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = resolutionChips.firstOrNull { it.second == checkedIds.firstOrNull() }?.first
                ?: BootstrapStore.RESOLUTION_SOFTWARE
            store.saveResolutionScale(value)
        }

        // Upscaling filter chips
        val upscaleGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.upscaleFilterChipGroup)
        when (store.loadUpscaleFilter()) {
            BootstrapStore.UPSCALE_XBRZ_6X -> upscaleGroup.check(R.id.upscaleChipXbrz)
            else -> upscaleGroup.check(R.id.upscaleChipOff)
        }
        upscaleGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.upscaleChipXbrz -> BootstrapStore.UPSCALE_XBRZ_6X
                else -> BootstrapStore.UPSCALE_OFF
            }
            store.saveUpscaleFilter(value)
        }

        val deinterlaceSwitch =
            content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.deinterlaceSwitch)
        deinterlaceSwitch.isChecked = store.loadDeinterlaceEnabled()
        deinterlaceSwitch.setOnCheckedChangeListener { _, isChecked ->
            store.saveDeinterlaceEnabled(isChecked)
        }

        val transparentMeshesSwitch =
            content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.transparentMeshesSwitch)
        transparentMeshesSwitch.isChecked = store.loadTransparentMeshesEnabled()
        transparentMeshesSwitch.setOnCheckedChangeListener { _, isChecked ->
            store.saveTransparentMeshesEnabled(isChecked)
        }

        val rewindSwitch =
            content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.rewindSwitch)
        rewindSwitch.isChecked = store.loadRewindEnabled()
        rewindSwitch.setOnCheckedChangeListener { _, isChecked ->
            store.saveRewindEnabled(isChecked)
        }

        val cartridgeGroup = content.findViewById<com.google.android.material.chip.ChipGroup>(R.id.cartridgeChipGroup)
        when (store.loadCartridge()) {
            BootstrapStore.CARTRIDGE_NONE -> cartridgeGroup.check(R.id.cartridgeChipNone)
            BootstrapStore.CARTRIDGE_DRAM_8MBIT -> cartridgeGroup.check(R.id.cartridgeChipDram8)
            BootstrapStore.CARTRIDGE_DRAM_32MBIT -> cartridgeGroup.check(R.id.cartridgeChipDram32)
            else -> cartridgeGroup.check(R.id.cartridgeChipAuto)
        }
        cartridgeGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.cartridgeChipNone -> BootstrapStore.CARTRIDGE_NONE
                R.id.cartridgeChipDram8 -> BootstrapStore.CARTRIDGE_DRAM_8MBIT
                R.id.cartridgeChipDram32 -> BootstrapStore.CARTRIDGE_DRAM_32MBIT
                else -> BootstrapStore.CARTRIDGE_AUTO
            }
            store.saveCartridge(value)
        }

        // RetroAchievements
        val cheevosAccountText = content.findViewById<TextView>(R.id.cheevosAccountText)
        val cheevosAccountButton = content.findViewById<MaterialButton>(R.id.cheevosAccountButton)
        val updateCheevosRow = {
            val signedIn = Achievements.isSignedIn(this)
            cheevosAccountText.text = if (signedIn) {
                getString(R.string.settings_cheevos_signed_in, Achievements.displayName(this))
            } else {
                getString(R.string.settings_cheevos_signed_out)
            }
            cheevosAccountButton.setText(if (signedIn) R.string.cheevos_sign_out else R.string.cheevos_sign_in)
        }
        updateCheevosRow()
        cheevosAccountButton.setOnClickListener {
            if (Achievements.isSignedIn(this)) {
                confirmCheevosSignOut(updateCheevosRow)
            } else {
                showCheevosSignIn(updateCheevosRow)
            }
        }
        content.findViewById<MaterialButton>(R.id.cheevosSignUpButton).setOnClickListener {
            AboutDialogs.openUrl(this, Achievements.SIGN_UP_URL)
        }
        val cheevosSwitch =
            content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.cheevosSwitch)
        cheevosSwitch.isChecked = Achievements.isEnabled(this)
        cheevosSwitch.setOnCheckedChangeListener { _, isChecked ->
            Achievements.setEnabled(this, isChecked)
        }
        val cheevosNotificationsSwitch = content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.cheevosNotificationsSwitch
        )
        cheevosNotificationsSwitch.isChecked = Achievements.notificationsEnabled(this)
        cheevosNotificationsSwitch.setOnCheckedChangeListener { _, isChecked ->
            Achievements.setNotificationsEnabled(this, isChecked)
        }

        // BIOS files: every one imported is a candidate for the disc's region
        val biosListText = content.findViewById<TextView>(R.id.biosListText)
        val updateBiosRow = {
            biosListText.text = BiosIdentifier.summary(this, paths.iplDir) ?: getString(R.string.not_set)
        }
        updateBiosRow()
        refreshBiosSettingsRow = updateBiosRow
        content.findViewById<MaterialButton>(R.id.addBiosButton).setOnClickListener {
            importIplLauncher.launch(arrayOf("*/*"))
        }
        content.findViewById<MaterialButton>(R.id.removeBiosButton).setOnClickListener {
            showRemoveBiosDialog(updateBiosRow)
        }

        // CD Block ROM: optional, and off by default since real firmware breaks some games
        val cdbValueText = content.findViewById<TextView>(R.id.cdbValueText)
        val removeCdbButton = content.findViewById<MaterialButton>(R.id.removeCdbButton)
        val updateCdbRow = { cdbPath: String? ->
            cdbValueText.text = cdbPath?.let(::fileLabel) ?: getString(R.string.not_set_optional)
            removeCdbButton.isVisible = cdbPath != null
        }
        updateCdbRow(resolveSelection().cdbPath)
        refreshCdbSettingsRow = updateCdbRow
        content.findViewById<MaterialButton>(R.id.importCdbButton).setOnClickListener {
            importCdbLauncher.launch(arrayOf("*/*"))
        }
        removeCdbButton.setOnClickListener {
            // resolveSelection falls back to any ROM left in the folder, so delete them all
            paths.cdbDir.listFiles()?.filter(File::isFile)?.forEach(File::delete)
            store.saveCdb(null)
            updateCdbRow(null)
            Toast.makeText(this, getString(R.string.cdb_removed), Toast.LENGTH_SHORT).show()
        }

        val touchControlsSwitch =
            content.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.touchControlsSwitch)
        touchControlsSwitch.isChecked = store.loadTouchControlsEnabled()
        touchControlsSwitch.setOnCheckedChangeListener { _, isChecked ->
            store.saveTouchControlsEnabled(isChecked)
        }

        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_NeonSaturn_LibrarySettingsDialog)
            .setView(content)
            .setCancelable(true)
            .create()

        content.findViewById<MaterialButton>(R.id.downloadCoversButton).setOnClickListener {
            val mode = currentViewMode
            if (mode == BootstrapStore.VIEW_MODE_LIST) {
                Toast.makeText(this, "Switch to NA Boxes or Japan view first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            CoverArtManager.prefetchAll(this, currentLibraryEntries, mode, paths)
            Toast.makeText(this, getString(R.string.covers_downloading), Toast.LENGTH_LONG).show()
        }

        content.findViewById<MaterialButton>(R.id.clearCoverCacheButton).setOnClickListener {
            dialog.dismiss()
            CoverArtManager.clearCache(paths)
            Toast.makeText(this, getString(R.string.covers_cache_cleared), Toast.LENGTH_SHORT).show()
        }

        content.findViewById<MaterialButton>(R.id.refreshLibraryButton).setOnClickListener {
            dialog.dismiss()
            refreshUi(forceRescan = true)
        }
        content.findViewById<MaterialButton>(R.id.redoSetupButton).setOnClickListener {
            dialog.dismiss()
            store.clearSetup()
            refreshUi(forceRescan = false)
        }
        content.findViewById<MaterialButton>(R.id.editTouchControlsButton).setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, TouchControlsEditorActivity::class.java))
        }
        // Opens on top of Settings so closing it returns there.
        content.findViewById<MaterialButton>(R.id.remapControllerButton).setOnClickListener {
            ControllerMappingDialog.show(this, R.style.ThemeOverlay_NeonSaturn_LibrarySettingsDialog, store)
        }

        content.findViewById<TextView>(R.id.aboutVersionText).text =
            getString(R.string.about_version, AboutDialogs.appVersion(this))
        // These open on top of Settings so backing out returns there.
        content.findViewById<MaterialButton>(R.id.aboutCreditsButton).setOnClickListener {
            AboutDialogs.showCredits(this)
        }
        content.findViewById<MaterialButton>(R.id.aboutLicensesButton).setOnClickListener {
            AboutDialogs.showLicences(this)
        }
        content.findViewById<MaterialButton>(R.id.aboutSourceButton).setOnClickListener {
            AboutDialogs.openSource(this)
        }
        content.findViewById<MaterialButton>(R.id.aboutPrivacyPolicyButton).setOnClickListener {
            AboutDialogs.openPrivacyPolicy(this)
        }

        dialog.setOnDismissListener {
            librarySettingsDialog = null
            refreshCdbSettingsRow = null
            refreshBiosSettingsRow = null
        }

        librarySettingsDialog = dialog
        dialog.show()
    }

    private fun showCheevosSignIn(onSignedIn: () -> Unit) {
        val content = LayoutInflater.from(this).inflate(R.layout.dialog_cheevos_login, null, false)
        val user = content.findViewById<TextView>(R.id.cheevosLoginUser)
        val password = content.findViewById<TextView>(R.id.cheevosLoginPassword)
        val status = content.findViewById<TextView>(R.id.cheevosLoginStatus)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cheevos_sign_in_title)
            .setIcon(R.drawable.ic_trophy)
            .setView(content)
            .setPositiveButton(R.string.cheevos_sign_in, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            val go = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            go.setOnClickListener {
                val u = user.text.toString().trim()
                val p = password.text.toString()
                if (u.isEmpty() || p.isEmpty()) return@setOnClickListener
                go.isEnabled = false
                status.setTextColor(
                    MaterialColors.getColor(status, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
                status.setText(R.string.cheevos_signing_in)
                status.visibility = View.VISIBLE
                // Blocking network call: the native client signs in and hands back a token.
                thread(name = "CheevosLogin") {
                    val result = runCatching { CheevosNative.login(u, p) }
                        .getOrElse { arrayOf("", it.message.orEmpty()) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result.getOrNull(0).isNullOrEmpty()) {
                            go.isEnabled = true
                            status.setTextColor(MaterialColors.getColor(status, androidx.appcompat.R.attr.colorError))
                            status.text = getString(R.string.cheevos_sign_in_error, result.getOrNull(1).orEmpty())
                        } else {
                            Achievements.signIn(this, result[0], result[1], result.getOrNull(2).orEmpty())
                            Toast.makeText(
                                this,
                                getString(R.string.cheevos_signed_in_toast, Achievements.displayName(this)),
                                Toast.LENGTH_SHORT
                            ).show()
                            onSignedIn()
                            dialog.dismiss()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmCheevosSignOut(onSignedOut: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cheevos_sign_out)
            .setMessage(R.string.cheevos_sign_out_confirm)
            .setPositiveButton(R.string.cheevos_sign_out) { _, _ ->
                Achievements.signOut(this)
                onSignedOut()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRemoveBiosDialog(onRemoved: () -> Unit) {
        val files = BiosIdentifier.listBiosFiles(paths.iplDir)
        if (files.size <= 1) {
            // The library needs a BIOS; Redo setup is the way to start over
            Toast.makeText(this, getString(R.string.bios_remove_last), Toast.LENGTH_SHORT).show()
            return
        }
        val labels = files.map { "${BiosIdentifier.label(this, BiosIdentifier.identify(it))}\n${it.name}" }
            .toTypedArray()
        val checked = BooleanArray(files.size)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bios_remove_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.bios_remove_confirm) { _, _ ->
                val toRemove = files.filterIndexed { index, _ -> checked[index] }
                if (toRemove.size == files.size) {
                    Toast.makeText(this, getString(R.string.bios_remove_last), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                toRemove.forEach(File::delete)
                // resolveSelection falls back to the first file left
                refreshUi(forceRescan = false)
                onRemoved()
            }
            .show()
    }

    private fun refreshLibrary(gamesFolderUri: String) {
        val scanGeneration = ++libraryScanGeneration
        currentGamesFolderUri = gamesFolderUri
        setLibraryLoading(true)
        emptyLibraryText.isVisible = false

        thread(name = "game-library-scan") {
            val result = runCatching {
                applicationContext.scanGameLibrary(Uri.parse(gamesFolderUri))
            }

            runOnUiThread {
                if (isFinishing || scanGeneration != libraryScanGeneration) {
                    return@runOnUiThread
                }

                setLibraryLoading(false)

                result.onSuccess { entries ->
                    currentLibraryEntries = entries
                    // Name games by their disc's hash in the background; covers rebind as names come in
                    DiscIdentifier.identifyAll(this, paths, entries) {
                        coverFlowAdapter?.notifyDataSetChanged()
                        libraryRecyclerView.post {
                            coverFlowTransformer.applyTransforms(libraryRecyclerView)
                        }
                    }
                    if (currentViewMode == BootstrapStore.VIEW_MODE_LIST) {
                        libraryAdapter.submitList(entries)
                    } else {
                        coverFlowAdapter?.submitList(entries)
                        coverFlowAdapter?.let { cfa ->
                            if (entries.isNotEmpty()) {
                                libraryRecyclerView.scrollToPosition(cfa.centerStartPosition())
                            }
                        }
                        val density = resources.displayMetrics.density
                        val coverflowTopPaddingPx =
                            resources.getDimensionPixelSize(R.dimen.coverflow_top_padding)
                        libraryRecyclerView.post {
                            updateCoverFlowPadding(
                                currentViewMode,
                                density,
                                coverflowTopPaddingPx
                            )
                            coverFlowTransformer.applyTransforms(libraryRecyclerView)
                        }
                    }
                    emptyLibraryText.isVisible = entries.isEmpty()
                    emptyLibraryText.text = getString(R.string.library_empty)
                }.onFailure { error ->
                    currentLibraryEntries = emptyList()
                    libraryAdapter.submitList(emptyList())
                    coverFlowAdapter?.submitList(emptyList())
                    emptyLibraryText.isVisible = true
                    emptyLibraryText.text = getString(
                        R.string.library_scan_error_inline,
                        error.message ?: error::class.java.simpleName
                    )
                }
            }
        }
    }

    private fun launchGame(entry: GameLibraryEntry) {
        if (launchInProgress) {
            return
        }

        val selection = resolveSelection()
        val validationError = validateCoreSelection(selection)
        if (validationError != null) {
            Toast.makeText(this, validationError, Toast.LENGTH_LONG).show()
            return
        }

        launchInProgress = true
        setLibraryLoading(true)

        thread(name = "game-launch-prep") {
            val result = runCatching {
                val stagedDisc = applicationContext.stageGameForLaunch(entry, paths)
                val gameControllerDbPath = applicationContext.installBundledGameControllerDb(paths).absolutePath
                val launchSelection = StoredLaunchSelection(
                    iplPath = selection.iplPath,
                    cdbPath = selection.cdbPath,
                    discPath = stagedDisc.absolutePath,
                    gamesFolderUri = selection.gamesFolderUri
                )

                validateSelection(launchSelection)?.let { error ->
                    throw IllegalStateException(error)
                }

                launchSelection to gameControllerDbPath
            }

            runOnUiThread {
                launchInProgress = false
                setLibraryLoading(false)
                if (isFinishing) {
                    return@runOnUiThread
                }

                result.onSuccess { (launchSelection, gameControllerDbPath) ->
                    startActivity(EmulatorActivity.createIntent(
                        this, launchSelection, paths, gameControllerDbPath,
                        aspectRatio = store.loadAspectRatio(),
                        textureFilter = store.loadTextureFilter(),
                        upscaleFilter = store.loadUpscaleFilter(),
                        resolutionScale = store.loadResolutionScale(),
                        deinterlace = store.loadDeinterlaceEnabled(),
                        transparentMeshes = store.loadTransparentMeshesEnabled(),
                        rewindEnabled = store.loadRewindEnabled(),
                        cartridge = store.loadCartridge()
                    ))
                }.onFailure { error ->
                    Toast.makeText(
                        this,
                        "Unable to launch ${entry.title}: ${error.message ?: error::class.java.simpleName}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun setLibraryLoading(loading: Boolean) {
        libraryProgressIndicator.isVisible = loading
        libraryRecyclerView.alpha = if (loading) 0.5f else 1.0f
        libraryRecyclerView.isEnabled = !loading
    }

    private fun fileLabel(path: String): String = File(path).name

    private fun folderLabel(uriString: String): String {
        val uri = Uri.parse(uriString)
        return androidx.documentfile.provider.DocumentFile.fromTreeUri(this, uri)?.name
            ?: uri.lastPathSegment
            ?: getString(R.string.games_folder_unknown)
    }

    private fun migrateLegacyStorageIfNeeded() {
        val legacyPaths = applicationContext.legacyNeonSaturnPaths()
        if (legacyPaths.root.absolutePath == paths.root.absolutePath || !legacyPaths.root.exists()) {
            return
        }

        runCatching {
            paths.ensureAll()
            legacyPaths.root.walkTopDown().forEach { source ->
                val relative = runCatching { source.relativeTo(legacyPaths.root) }.getOrNull() ?: return@forEach
                val target = File(paths.root, relative.path)
                if (source.isDirectory) {
                    if (!target.exists()) {
                        target.mkdirs()
                    }
                } else if (source.isFile && !target.exists()) {
                    target.parentFile?.mkdirs()
                    source.copyTo(target)
                }
            }
            store.migratePaths(legacyPaths.root, paths.root)
        }.onFailure { error ->
            Toast.makeText(
                this,
                "Storage migration warning: ${error.message ?: error::class.java.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun resolveSelection(): StoredLaunchSelection {
        val stored = store.load()
        val resolvedIplPath = resolveStoredOrFirst(stored.iplPath, paths.iplDir, ROM_EXTENSIONS)
        val resolvedCdbPath = resolveStoredOrFirst(stored.cdbPath, paths.cdbDir, ROM_EXTENSIONS)

        if (resolvedIplPath != stored.iplPath || resolvedCdbPath != stored.cdbPath) {
            store.save(
                stored.copy(
                    iplPath = resolvedIplPath,
                    cdbPath = resolvedCdbPath
                )
            )
        }

        return stored.copy(
            iplPath = resolvedIplPath,
            cdbPath = resolvedCdbPath,
            discPath = null
        )
    }

    private fun resolveStoredOrFirst(
        storedPath: String?,
        directory: File,
        allowedExtensions: Set<String>
    ): String? {
        if (storedPath != null && File(storedPath).isFile) {
            return storedPath
        }

        return directory.listFiles()
            ?.asSequence()
            ?.filter(File::isFile)
            ?.filter { file -> file.extension.lowercase(Locale.ROOT) in allowedExtensions }
            ?.sortedBy { file -> file.name.lowercase(Locale.ROOT) }
            ?.firstOrNull()
            ?.absolutePath
    }

    private fun validateCoreSelection(selection: StoredLaunchSelection): String? {
        val iplPath = selection.iplPath ?: return getString(R.string.validation_missing_bios)
        if (!File(iplPath).isFile) {
            return getString(R.string.validation_missing_selected_bios, paths.iplDir.absolutePath)
        }

        val cdbPath = selection.cdbPath
        if (cdbPath != null && !File(cdbPath).isFile) {
            store.saveCdb(null)
            return getString(R.string.validation_missing_selected_cdb, paths.cdbDir.absolutePath)
        }

        return null
    }

    private fun validateSelection(selection: StoredLaunchSelection): String? {
        validateCoreSelection(selection)?.let { return it }

        val discPath = selection.discPath ?: return getString(R.string.validation_missing_disc)
        val discFile = File(discPath)
        if (!discFile.isFile) {
            return getString(R.string.validation_missing_selected_disc)
        }

        if (isLikelyMultiFileDescriptor(discFile) && !hasLikelyCompanionFiles(discFile)) {
            return getString(R.string.validation_missing_companion_disc_files)
        }

        return null
    }

    private fun isLikelyMultiFileDescriptor(file: File): Boolean =
        file.extension.lowercase(Locale.ROOT) in MULTI_FILE_DISC_DESCRIPTOR_EXTENSIONS

    private fun hasLikelyCompanionFiles(file: File): Boolean {
        val companionExtensions = when (file.extension.lowercase(Locale.ROOT)) {
            "cue" -> setOf("bin", "wav", "mp3", "flac", "ogg")
            "ccd" -> setOf("img", "sub")
            "mds" -> setOf("mdf")
            else -> emptySet()
        }
        if (companionExtensions.isEmpty()) {
            return true
        }

        val parent = file.parentFile ?: return false
        return parent.listFiles()
            ?.any { candidate ->
                candidate.isFile &&
                    candidate != file &&
                    candidate.extension.lowercase(Locale.ROOT) in companionExtensions
            } == true
    }

    private fun applyToggleIcon(mode: Int) {
        val (iconRes, descRes, useTint) = when (mode) {
            BootstrapStore.VIEW_MODE_NA_COVERS    -> Triple(R.drawable.coverflow_box,        R.string.view_mode_na_covers,    false)
            BootstrapStore.VIEW_MODE_JAPAN_COVERS -> Triple(R.drawable.coverflow_jewel_case, R.string.view_mode_japan_covers, false)
            else                                  -> Triple(R.drawable.list_24px,            R.string.view_mode_list,         true)
        }
        viewModeToggleButton.contentDescription = getString(descRes)
        if (useTint) {
            viewModeToggleButton.setImageResource(iconRes)
            viewModeToggleButton.imageTintList = android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    viewModeToggleButton, com.google.android.material.R.attr.colorOnSurface
                )
            )
        } else {
            // Complex coverflow vectors collapse into a solid blob when scaled
            // straight to ~36px. Rasterize at native (300dp) size, then let
            // the ImageButton downscale that bitmap with bilinear filtering.
            viewModeToggleButton.imageTintList = null
            viewModeToggleButton.setImageBitmap(rasterizeVector(iconRes))
        }
    }

    private fun rasterizeVector(@androidx.annotation.DrawableRes res: Int): android.graphics.Bitmap {
        val drawable = androidx.appcompat.content.res.AppCompatResources.getDrawable(this, res)!!
        val w = drawable.intrinsicWidth.coerceAtLeast(1)
        val h = drawable.intrinsicHeight.coerceAtLeast(1)
        val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        return bitmap
    }

    private fun applyViewMode(mode: Int) {
        // Detach coverflow helpers from previous mode
        snapHelper?.attachToRecyclerView(null)
        snapHelper = null
        libraryRecyclerView.removeOnScrollListener(coverFlowTransformer)

        val density = resources.displayMetrics.density
        val px24 = (24 * density).toInt()
        val coverflowTopPaddingPx = resources.getDimensionPixelSize(R.dimen.coverflow_top_padding)

        if (mode == BootstrapStore.VIEW_MODE_LIST) {
            // Restore default clipping so list items don't render under the header
            libraryRecyclerView.clipChildren = true
            (libraryRecyclerView.parent as? android.view.ViewGroup)?.clipChildren = true

            libraryRecyclerView.layoutManager = LinearLayoutManager(this)
            libraryRecyclerView.adapter = libraryAdapter
            libraryRecyclerView.setPadding(px24, 0, px24, px24)
            libraryRecyclerView.clipToPadding = false
            libraryAdapter.submitList(currentLibraryEntries)
        } else {
            val il = CoverArtManager.imageLoader(this, paths)
            val cfa = CoverFlowAdapter(::launchGame, mode, il, paths)
            coverFlowAdapter = cfa

            libraryRecyclerView.layoutManager =
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            libraryRecyclerView.adapter = cfa
            libraryRecyclerView.clipToPadding = false
            // Let transformed/translated neighbors render without being clipped at recycler edges.
            libraryRecyclerView.clipChildren = false
            (libraryRecyclerView.parent as? android.view.ViewGroup)?.clipChildren = false

            // Center first/last item horizontally and, in portrait, center the
            // coverflow vertically once the RecyclerView has its measured size.
            libraryRecyclerView.post {
                updateCoverFlowPadding(mode, density, coverflowTopPaddingPx)
            }

            // PagerSnapHelper: snaps one cover at a time, centered — the right feel for coverflow.
            val snap = PagerSnapHelper()
            snap.attachToRecyclerView(libraryRecyclerView)
            snapHelper = snap

            libraryRecyclerView.addOnScrollListener(coverFlowTransformer)

            cfa.submitList(currentLibraryEntries)
            if (currentLibraryEntries.isNotEmpty()) {
                libraryRecyclerView.scrollToPosition(cfa.centerStartPosition())
            }

            libraryRecyclerView.post {
                coverFlowTransformer.applyTransforms(libraryRecyclerView)
            }

            // Load the saved/bundled cover index, then refresh it online; when ready, rebind all visible items so covers appear
            CoverArtManager.ensureIndexLoaded(this, paths, mode) {
                coverFlowAdapter?.notifyDataSetChanged()
                libraryRecyclerView.post {
                    coverFlowTransformer.applyTransforms(libraryRecyclerView)
                }
            }
        }
    }

    private fun updateCoverFlowPadding(mode: Int, density: Float, minTopPaddingPx: Int) {
        val itemWidthPx = (COVERFLOW_ITEM_WIDTH_DP * density).toInt()
        val hPad = ((libraryRecyclerView.width - itemWidthPx) / 2).coerceAtLeast(0)
        val topPad = coverFlowTopPaddingFor(mode, density, minTopPaddingPx)
        libraryRecyclerView.setPadding(hPad, topPad, hPad, 0)
    }

    private fun coverFlowTopPaddingFor(mode: Int, density: Float, minTopPaddingPx: Int): Int {
        if (resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT) {
            return minTopPaddingPx
        }

        val availableHeight = libraryRecyclerView.height
        if (availableHeight <= 0) return minTopPaddingPx

        val measuredItemHeight = maxVisibleCoverFlowChildHeight()
        val itemHeight = if (measuredItemHeight > 0) {
            measuredItemHeight
        } else {
            estimatedCoverFlowItemHeightPx(mode, density)
        }
        val centeredTopPadding = ((availableHeight - itemHeight) / 2f).toInt()
        return centeredTopPadding.coerceAtLeast(minTopPaddingPx)
    }

    private fun maxVisibleCoverFlowChildHeight(): Int {
        var maxHeight = 0
        for (i in 0 until libraryRecyclerView.childCount) {
            maxHeight = maxHeight.coerceAtLeast(libraryRecyclerView.getChildAt(i).height)
        }
        return maxHeight
    }

    private fun estimatedCoverFlowItemHeightPx(mode: Int, density: Float): Int {
        val coverHeightDp = if (mode == BootstrapStore.VIEW_MODE_NA_COVERS) {
            COVERFLOW_NA_COVER_HEIGHT_DP
        } else {
            COVERFLOW_JAPAN_COVER_HEIGHT_DP
        }
        val reflectionHeightDp = if (mode == BootstrapStore.VIEW_MODE_NA_COVERS) {
            COVERFLOW_NA_REFLECTION_HEIGHT_DP
        } else {
            COVERFLOW_JAPAN_REFLECTION_HEIGHT_DP
        }
        return ((coverHeightDp + reflectionHeightDp + COVERFLOW_TITLE_SPACE_DP) * density).toInt()
    }

    private companion object {
        const val COVERFLOW_ITEM_WIDTH_DP = 160
        const val COVERFLOW_NA_COVER_HEIGHT_DP = 228
        const val COVERFLOW_JAPAN_COVER_HEIGHT_DP = 146
        const val COVERFLOW_NA_REFLECTION_HEIGHT_DP = 68
        const val COVERFLOW_JAPAN_REFLECTION_HEIGHT_DP = 44
        const val COVERFLOW_TITLE_SPACE_DP = 54

        val ROM_EXTENSIONS = setOf("bin", "rom")
        val MULTI_FILE_DISC_DESCRIPTOR_EXTENSIONS = setOf("cue", "ccd", "mds")
    }
}

package uk.co.armedpineapple.innoextract

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.content.pm.PackageManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.ViewModelProvider
import androidx.palette.graphics.Palette
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.mikepenz.aboutlibraries.LibsBuilder
import uk.co.armedpineapple.innoextract.databinding.ActivityMainBinding
import uk.co.armedpineapple.innoextract.fragments.FileValidationErrorFragment
import uk.co.armedpineapple.innoextract.fragments.IntroFragment
import uk.co.armedpineapple.innoextract.fragments.OnFragmentInteractionListener
import uk.co.armedpineapple.innoextract.fragments.ProgressFragment
import uk.co.armedpineapple.innoextract.fragments.SelectorFragment
import uk.co.armedpineapple.innoextract.gogapi.GogGame
import uk.co.armedpineapple.innoextract.service.Configuration
import uk.co.armedpineapple.innoextract.service.ExtractService
import uk.co.armedpineapple.innoextract.service.InnoValidationResult
import uk.co.armedpineapple.innoextract.services.FirstLaunchService
import uk.co.armedpineapple.innoextract.viewmodels.ExtractionViewModel
import javax.inject.Inject

class MainActivity : OnFragmentInteractionListener, AppCompatActivity() {

    @Inject
    lateinit var firstLaunchService: FirstLaunchService

    private var isServiceBound = false
    private var bindRequested = false
    private var connection = Connection()
    var launchIntent: Intent? = null

    private var _binding: ActivityMainBinding? = null
    private val binding get() = _binding!!

    private lateinit var extractionViewModel: ExtractionViewModel

    private val configuration = Configuration(
        showOngoingNotification = true, showFinalNotification = true
    )

    private lateinit var extractService: ExtractService

    private var shouldShowInstructions = false

    private fun showProgressFragment() {
        if (supportFragmentManager.findFragmentByTag(PROGRESS_FRAGMENT_TAG) != null) return
        val bottomFragment = supportFragmentManager.findFragmentById(R.id.bottomFragment)

        if (bottomFragment != null) {
            supportFragmentManager.beginTransaction()
                .setCustomAnimations(R.anim.slide_in_bottom, R.anim.slide_out_bottom)
                .hide(bottomFragment)
                .add(R.id.bottomFragment, ProgressFragment(), PROGRESS_FRAGMENT_TAG)
                .setReorderingAllowed(true).commitAllowingStateLoss()
        }
    }

    private fun showSelectorFragment() {
        val selectorFragment = supportFragmentManager.findFragmentByTag(SELECTOR_FRAGMENT_TAG)
        val progressFragment = supportFragmentManager.findFragmentByTag(PROGRESS_FRAGMENT_TAG)

        var transaction = supportFragmentManager.beginTransaction()
            .setCustomAnimations(R.anim.slide_in_bottom, R.anim.slide_out_bottom)

        progressFragment?.let { transaction = transaction.remove(progressFragment) }

        transaction = if (selectorFragment != null) {
            transaction.show(selectorFragment)
        } else {
            transaction.add(R.id.bottomFragment, SelectorFragment(), SELECTOR_FRAGMENT_TAG)
        }

        transaction.setReorderingAllowed(true).commitAllowingStateLoss()
    }

    inner class Connection : ServiceConnection {
        override fun onServiceDisconnected(className: ComponentName?) {
            Log.d(Companion.LOG_TAG, "Service disconnected")
            isServiceBound = false
        }

        override fun onServiceConnected(className: ComponentName?, binder: IBinder?) {
            Log.d(Companion.LOG_TAG, "Service connected")
            extractService = (binder as ExtractService.ServiceBinder).service
            isServiceBound = true
            if (extractService.isExtracting) {
                extractService.reconnect(extractionViewModel)
                showProgressFragment()
            }

            if (launchIntent != null) {
                val uri = launchIntent?.data
                if (uri != null) {
                    (supportFragmentManager.findFragmentById(R.id.bottomFragment) as? SelectorFragment)?.onNewFile(
                        uri
                    )
                }
                launchIntent = null
            }
        }
    }


    override fun onFileSelected() {
        if (!isServiceBound || extractService.isExtracting) {
            return
        }

        extractionViewModel.fileUri?.let {
            val result = try {
                extractService.check(it)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Could not read installer", e)
                InnoValidationResult(false, -1, byteArrayOf(), byteArrayOf())
            }
            extractionViewModel.onFileValidated(result)
            if (!result.isValid) {
                val errorFragment = FileValidationErrorFragment()
                errorFragment.show(supportFragmentManager, "error")
            }
        }
    }

    override fun onReturnButtonPressed() {
        binding.backgroundImg.setImageDrawable(null)
        binding.iconImage.setImageDrawable(AppCompatResources.getDrawable(this, R.drawable.ic_logo))
        showSelectorFragment()
        extractionViewModel.reset()
    }

    override fun onExtractButtonPressed() {
        if (!isServiceBound || extractService.isExtracting) {
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !notificationPermissionRequested
        ) {
            notificationPermissionRequested = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST)
            return
        }
        startExtraction()
    }

    private var notificationPermissionRequested = false

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_REQUEST) startExtraction()
    }

    fun confirmExtractionRetry() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.retry_extraction)
            .setMessage(R.string.retry_extraction_message)
            .setNeutralButton(R.string.start_again) { _, _ -> onReturnButtonPressed() }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.retry_extraction) { _, _ -> startExtraction(false) }
            .show()
    }

    private fun startExtraction(verifyInstaller: Boolean = true) {
        val source = extractionViewModel.fileUri ?: return
        val target = extractionViewModel.target.value ?: return
        if (!isServiceBound || extractService.isExtracting) return
        extractionViewModel.onRetryStarted()
        showProgressFragment()
        toast(getString(R.string.extracting_simple), Toast.LENGTH_SHORT)
        try {
            extractService.extract(
                source, extractionViewModel.parts, target, extractionViewModel, configuration, verifyInstaller
            )
        } catch (e: Exception) {
            extractionViewModel.onFailure(e)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationPermissionRequested = savedInstanceState?.getBoolean("notificationAsked") == true

        WindowCompat.setDecorFitsSystemWindows(window, false)

        (application as AndroidApplication).component.inject(this)

        Log.d(Companion.LOG_TAG, "Binding service")
        val i = Intent(this, ExtractService::class.java)
        bindRequested =
            bindService(i, connection, Context.BIND_ABOVE_CLIENT or Context.BIND_AUTO_CREATE)
        Log.d(Companion.LOG_TAG, "Service connected? : $bindRequested")

        extractionViewModel = ViewModelProvider(this)[ExtractionViewModel::class.java]
        extractionViewModel.gogGame.observe(this) { game: GogGame? ->
            if (game != null) {
                val background = binding.backgroundImg
                val logo = binding.iconImage
                Glide.with(this).asBitmap().load(game.backgroundImg.toString())
                    .listener(object : RequestListener<Bitmap> {
                        override fun onLoadFailed(
                            e: GlideException?,
                            model: Any?,
                            target: Target<Bitmap>?,
                            isFirstResource: Boolean
                        ): Boolean {
                            return true
                        }

                        override fun onResourceReady(
                            resource: Bitmap?,
                            model: Any?,
                            target: Target<Bitmap>?,
                            dataSource: DataSource?,
                            isFirstResource: Boolean
                        ): Boolean {
                            resource?.let {
                                val palette = Palette.Builder(it).generate()
                                palette.dominantSwatch?.let { swatch ->
                                    binding.title.setTextColor(swatch.titleTextColor)
                                    binding.subtitle.setTextColor(swatch.bodyTextColor)
                                }
                            }

                            return false
                        }
                    }).into(background)

                Glide.with(this).asBitmap().load(game.logoImg.toString()).into(logo)
            } else {
                binding.backgroundImg.setImageDrawable(null)
                binding.iconImage.setImageDrawable(
                    AppCompatResources.getDrawable(
                        this, R.drawable.ic_logo
                    )
                )
            }
        }
        val binding: ActivityMainBinding =
            DataBindingUtil.setContentView(this, R.layout.activity_main)
        binding.lifecycleOwner = this
        binding.vm = extractionViewModel
        _binding = binding

        if (savedInstanceState == null) showSelectorFragment()
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainMotion) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right,
                bottom = bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.mainMotion)

        binding.bottomFragment.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateMotion() }
        configureMenu()

        launchIntent = intent
        shouldShowInstructions = firstLaunchService.isFirstLaunch

        updateMotion()
    }

    private fun configureMenu() {
        binding.toolbar.setTitle(R.string.app_name)
        val ossMenu = binding.toolbar.menu.add(getString(R.string.open_source_software))
        ossMenu.setOnMenuItemClickListener {

            LibsBuilder().withLicenseShown(true).withLicenseDialog(true).start(this)
            true
        }
        val aboutMenu = binding.toolbar.menu.add(getString(R.string.about))
        aboutMenu.setOnMenuItemClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage(getString(R.string.about_details, BuildConfig.VERSION_NAME))
                .setNeutralButton(R.string.source_code) { _, _ ->
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/NotADeveloper4665/InnoDroid")))
                }
                .setPositiveButton(android.R.string.ok, null)
                .show()
            true
        }
    }

    private fun updateMotion() {
        val binding = _binding

        if (binding?.bottomScrollView != null) {
            val scrollView = binding.bottomScrollView
            if (scrollView.canScrollVertically(-1) || scrollView.canScrollVertically(1)) {
                binding.mainMotion.enableTransition(R.id.drag_transition, true)
            } else {
                binding.mainMotion.enableTransition(R.id.drag_transition, false)
                binding.mainMotion.setConstraintSet(binding.mainMotion.getConstraintSet(R.id.expanded))
            }
        }
    }


    override fun onStart() {
        super.onStart()
        if (isServiceBound && extractService.isExtracting) {
            showProgressFragment()
        }

        if (shouldShowInstructions) {
            val introFragment = IntroFragment()
            introFragment.show(supportFragmentManager, "intro_fragment")
            shouldShowInstructions = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("notificationAsked", notificationPermissionRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (bindRequested) unbindService(connection)
        isServiceBound = false
    }

    companion object {
        private const val NOTIFICATION_REQUEST = 1
        private const val SELECTOR_FRAGMENT_TAG = "selector"
        private const val PROGRESS_FRAGMENT_TAG = "progress"
        private const val LOG_TAG = "MainActivity"
    }
}



package uk.co.armedpineapple.innoextract.viewmodels

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uk.co.armedpineapple.innoextract.gogapi.GogGame
import uk.co.armedpineapple.innoextract.gogapi.OkHttpGogApi
import uk.co.armedpineapple.innoextract.service.InnoValidationResult
import uk.co.armedpineapple.innoextract.service.ExtractCallback
import uk.co.armedpineapple.innoextract.service.ExtractService
import uk.co.armedpineapple.innoextract.R

class ExtractionViewModel(application: Application) : AndroidViewModel(application), ExtractCallback {

    private val mutableGogGame: MutableLiveData<GogGame?> = MutableLiveData<GogGame?>()
    private val mutableValidationResult: MutableLiveData<InnoValidationResult?> =
        MutableLiveData<InnoValidationResult?>()
    private val mutableTitle: MutableLiveData<String> = MutableLiveData<String>()
    private val mutableSubtitle: MutableLiveData<String> = MutableLiveData<String>()
    private val mutableTarget: MutableLiveData<Uri?> = MutableLiveData<Uri?>()
    private val mutableProgress: MutableLiveData<Int> = MutableLiveData<Int>()
    private val mutableStatus: MutableLiveData<String> = MutableLiveData<String>()
    private val mutableIsComplete: MutableLiveData<Boolean> = MutableLiveData<Boolean>()
    private val mutableIsError: MutableLiveData<Boolean> = MutableLiveData<Boolean>()
    private val mutableCurrentFile: MutableLiveData<String> = MutableLiveData<String>()

    private val gogApi = OkHttpGogApi(context = application.applicationContext)
    private var gogUpdateJob: Job? = null
    private var validationJob: Job? = null
    private val mutableValidationError = MutableLiveData<String?>()
    val validationError: LiveData<String?> = mutableValidationError

    val gogGame: LiveData<GogGame?> = mutableGogGame
    val validationResult: LiveData<InnoValidationResult?> = mutableValidationResult
    val target: LiveData<Uri?> = mutableTarget
    val title: LiveData<String> = mutableTitle
    val subtitle: LiveData<String> = mutableSubtitle
    val progress: LiveData<Int> = mutableProgress
    val currentFile: LiveData<String> = mutableCurrentFile
    val status: LiveData<String> = mutableStatus
    val isComplete: LiveData<Boolean> = mutableIsComplete
    val isError: LiveData<Boolean> = mutableIsError
    var fileUri: Uri? = null
        private set
    var parts: List<Uri> = emptyList()
        private set


    fun onFileSelected(uri: Uri, parts: List<Uri>) {
        validationJob?.cancel()
        gogUpdateJob?.cancel()
        mutableValidationError.value = null
        mutableValidationResult.value = null
        mutableGogGame.value = null
        mutableTitle.value = ""
        mutableSubtitle.value = ""
        fileUri = uri
        this.parts = parts
    }

    fun validateSelection(service: ExtractService) {
        val selected = fileUri ?: return
        validationJob?.cancel()
        validationJob = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { service.check(selected) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Could not read installer", e)
                onFileValidated(InnoValidationResult(false, -1, byteArrayOf(), byteArrayOf()))
                mutableValidationError.value = e.localizedMessage
                    ?: getApplication<Application>().getString(R.string.could_not_open_installer)
                return@launch
            }

            onFileValidated(result)
            if (!result.isValid) {
                mutableValidationError.value = getApplication<Application>().getString(
                    R.string.this_file_is_not_a_valid_inno_setup_installer_and_cannot_be_extracted_using_this_application
                )
            }
        }
    }

    fun clearValidationError() {
        mutableValidationError.value = null
    }

    private fun onFileValidated(validationResult: InnoValidationResult) {
        gogUpdateJob?.cancel("Got new validation result.")
        mutableGogGame.value = null
        mutableValidationResult.value = validationResult
        if (validationResult.isValid) {
            mutableTitle.value = validationResult.title
            mutableSubtitle.value = "Inno Setup " + validationResult.version
            if (validationResult.isGogInstaller) {
                gogUpdateJob = viewModelScope.launch {
                    try {
                        val gogGame = gogApi.getGameDetails((validationResult.gogId))
                        if (isActive) {
                            mutableGogGame.value = gogGame
                            mutableTitle.value = gogGame.title
                            mutableSubtitle.value =
                                validationResult.title + " (Inno Setup " + validationResult.version + ")"
                        }
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Wasn't able to get gog details. ${e.localizedMessage}")
                    }
                }
            }
        } else {
            mutableGogGame.value = null
            mutableTitle.value = ""
            mutableSubtitle.value = ""
        }
    }

    fun updateTarget(uri: Uri) {
        mutableTarget.value = uri
    }

    fun updateProgress(progress: Int) {
        mutableProgress.value = progress
    }

    fun updateStatus(status: String) {
        mutableStatus.value = status
    }

    override fun onProgress(value: Long, max: Long, file: String) {
        val percent = if (max > 0) (100.0 * value / max).toInt() else 0
        mutableProgress.postValue(percent)
        mutableStatus.postValue(file)
    }

    override fun onSuccess() = onComplete()

    override fun onFailure(e: Exception) {
        Log.e(LOG_TAG, "Extraction failed", e)
        mutableCanRetry.value = e is ExtractService.PreflightIntegrityException
        mutableStatus.value = e.localizedMessage ?: getApplication<Application>().getString(R.string.failed)
        onFail()
    }

    private val mutableCanRetry = MutableLiveData(false)
    val canRetry: LiveData<Boolean> = mutableCanRetry

    fun onRetryStarted() {
        mutableCanRetry.value = false
        mutableIsError.value = false
        mutableStatus.value = ""
        mutableProgress.value = 0
    }

    fun onComplete() {
        mutableProgress.value = 100
        mutableIsComplete.value = true
    }

    fun onFail() {
        mutableIsError.value = true
    }

    fun reset() {
        validationJob?.cancel()
        mutableValidationError.value = null
        mutableCanRetry.value = false
        fileUri = null
        parts = emptyList()
        gogUpdateJob?.cancel()
        mutableTarget.value = null
        mutableProgress.value = 0
        mutableStatus.value = ""
        mutableIsComplete.value = false
        mutableIsError.value = false
        mutableGogGame.value = null
        mutableTitle.value = ""
        mutableSubtitle.value = ""
        mutableValidationResult.value = null
    }

    companion object {
        private const val LOG_TAG = "ExtractionViewModel"
    }
}

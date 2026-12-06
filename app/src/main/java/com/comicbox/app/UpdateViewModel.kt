package com.comicbox.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.comicbox.app.data.AppUpdate
import com.comicbox.app.data.AppUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    var available by mutableStateOf<AppUpdate?>(null)
        private set
    var checking by mutableStateOf(false)
        private set
    var percent by mutableStateOf<Int?>(null)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var ready by mutableStateOf<File?>(null)
        private set
    var installRequested by mutableStateOf(false)
        private set
    val installedVersion = AppUpdates.installed(application).versionName.orEmpty()
    val busy get() = checking || percent != null

    fun check() {
        if (busy) return
        checking = true; message = null; available = null; ready = null
        viewModelScope.launch {
            try {
                val update = AppUpdates.check()
                if (update.code > AppUpdates.code(AppUpdates.installed(getApplication()))) available = update
                else message = R.string.update_current
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { message = R.string.update_check_failed }
            finally { checking = false }
        }
    }
    fun download() {
        if (busy) return
        val update = available ?: return
        if (ready?.exists() == true) { installRequested = true; return }
        percent = 0; message = null
        viewModelScope.launch {
            try {
                ready = AppUpdates.download(getApplication(), update) { value -> withContext(Dispatchers.Main) { percent = value } }
                installRequested = true
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { message = R.string.update_download_failed }
            finally { percent = null }
        }
    }
    fun consumeInstall() { installRequested = false }
    fun installFailed() { message = R.string.update_install_failed }
}

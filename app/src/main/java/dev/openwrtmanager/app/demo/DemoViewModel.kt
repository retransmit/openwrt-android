package dev.openwrtmanager.app.demo

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Backs the "Try without a router" button. */
@HiltViewModel
class DemoViewModel @Inject constructor(private val starter: DemoStarter) : ViewModel() {
    fun start(onStarted: () -> Unit = {}) {
        viewModelScope.launch {
            starter.start()
            onStarted()
        }
    }
}

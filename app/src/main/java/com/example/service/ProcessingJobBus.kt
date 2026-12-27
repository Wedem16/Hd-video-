package com.example.service

import com.example.model.EnhancementConfig
import com.example.model.OnlineServerConfig
import com.example.model.ProcessingJobState
import com.example.model.VideoMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PendingProcessingRequest(
    val metadata: VideoMetadata,
    val config: EnhancementConfig,
    val onlineServerConfig: OnlineServerConfig = OnlineServerConfig()
)

object ProcessingJobBus {
    private val _jobState = MutableStateFlow<ProcessingJobState>(ProcessingJobState.Idle)
    val jobState: StateFlow<ProcessingJobState> = _jobState.asStateFlow()

    @Volatile
    var pendingRequest: PendingProcessingRequest? = null

    fun publish(state: ProcessingJobState) {
        _jobState.value = state
    }

    fun resetToIdle() {
        _jobState.value = ProcessingJobState.Idle
    }
}

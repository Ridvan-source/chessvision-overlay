package com.chessvision.analyzer.data

import android.graphics.Rect
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object AnalysisRepository {

    private val _state = MutableStateFlow(AnalysisState())
    val state: StateFlow<AnalysisState> = _state.asStateFlow()

    private val _engineConfig = MutableStateFlow(EngineConfig())
    val engineConfig: StateFlow<EngineConfig> = _engineConfig.asStateFlow()

    private val _visualConfig = MutableStateFlow(VisualConfig())
    val visualConfig: StateFlow<VisualConfig> = _visualConfig.asStateFlow()

    private val _themeConfig = MutableStateFlow(BoardThemeConfig())
    val themeConfig: StateFlow<BoardThemeConfig> = _themeConfig.asStateFlow()

    private val _commands = MutableSharedFlow<ServiceCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<ServiceCommand> = _commands.asSharedFlow()

    fun updateState(transform: (AnalysisState) -> AnalysisState) {
        _state.update(transform)
    }

    fun updateEngineConfig(transform: (EngineConfig) -> EngineConfig) {
        _engineConfig.update(transform)
    }

    fun updateVisualConfig(transform: (VisualConfig) -> VisualConfig) {
        _visualConfig.update(transform)
    }

    fun updateThemeConfig(transform: (BoardThemeConfig) -> BoardThemeConfig) {
        _themeConfig.update(transform)
    }

    fun sendCommand(command: ServiceCommand) {
        _commands.tryEmit(command)
    }

    fun setManualCalibrationRect(rect: Rect) {
        _state.update {
            it.copy(
                boardRect = rect,
                isManualCalibration = true,
                isBoardLocked = true,
                statusMessage = "Kalibrasi manual diterapkan (${rect.width()}x${rect.height()})"
            )
        }
        sendCommand(ServiceCommand.ApplyManualCalibration(rect))
    }
}

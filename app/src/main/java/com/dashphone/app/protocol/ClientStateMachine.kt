package com.dashphone.app.protocol

class ClientStateMachine(initial: ClientState = ClientState.UNPAIRED) {
    var state: ClientState = initial
        private set

    fun transition(command: CommandType): TransitionResult {
        val next = when (command) {
            CommandType.GET_CAPABILITIES, CommandType.GET_STATUS -> state
            CommandType.START_CAMERA -> if (state == ClientState.ARMED_IDLE) ClientState.CAMERA_ACTIVE else null
            CommandType.STOP_CAMERA -> if (state == ClientState.CAMERA_ACTIVE) ClientState.ARMED_IDLE else null
            CommandType.START_RECORDING -> if (state == ClientState.CAMERA_ACTIVE) ClientState.RECORDING else null
            CommandType.STOP_RECORDING -> if (state == ClientState.RECORDING) ClientState.CAMERA_ACTIVE else null
            CommandType.TAKE_PHOTO -> if (state == ClientState.CAMERA_ACTIVE || state == ClientState.RECORDING) state else null
            CommandType.SET_LENS,
            CommandType.SET_QUALITY,
            CommandType.SET_AUDIO,
            CommandType.SET_HDR,
            CommandType.SET_STABILIZATION,
            -> {
                if (state == ClientState.ARMED_IDLE || state == ClientState.CAMERA_ACTIVE) state else null
            }
        }
        return if (next != null) {
            state = next
            TransitionResult.Accepted(next)
        } else {
            TransitionResult.Rejected(
                ProtocolError(ErrorCode.INVALID_STATE, "$command is invalid while client is $state"),
            )
        }
    }

    fun paired() { if (state == ClientState.UNPAIRED) state = ClientState.STANDBY }
    fun unpaired() { state = ClientState.UNPAIRED }
    fun arm() { if (state == ClientState.STANDBY) state = ClientState.ARMED_IDLE }
    fun disarm() { if (state != ClientState.UNPAIRED) state = ClientState.STANDBY }
    fun fail() { state = ClientState.ERROR }
}

sealed interface TransitionResult {
    data class Accepted(val state: ClientState) : TransitionResult
    data class Rejected(val error: ProtocolError) : TransitionResult
}

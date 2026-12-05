package com.dashphone.app.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientStateMachineTest {
    @Test
    fun normalCaptureFlow_hasExplicitStates() {
        val machine = ClientStateMachine()
        machine.paired()
        machine.arm()

        assertAccepted(machine.transition(CommandType.START_CAMERA), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.START_RECORDING), ClientState.RECORDING)
        assertAccepted(machine.transition(CommandType.STOP_RECORDING), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.STOP_CAMERA), ClientState.ARMED_IDLE)
    }

    @Test
    fun qualityChangeWhileRecording_isRejectedWithoutChangingState() {
        val machine = ClientStateMachine(ClientState.CAMERA_ACTIVE)
        machine.transition(CommandType.START_RECORDING)

        val result = machine.transition(CommandType.SET_QUALITY)

        assertTrue(result is TransitionResult.Rejected)
        assertEquals(ClientState.RECORDING, machine.state)
    }

    @Test
    fun repeatedStartRecording_isRejected() {
        val machine = ClientStateMachine(ClientState.CAMERA_ACTIVE)
        assertTrue(machine.transition(CommandType.START_RECORDING) is TransitionResult.Accepted)
        assertTrue(machine.transition(CommandType.START_RECORDING) is TransitionResult.Rejected)
    }

    @Test
    fun hdrCanChangeWhileCameraIsActiveButNotWhileRecording() {
        val machine = ClientStateMachine(ClientState.ARMED_IDLE)
        assertAccepted(machine.transition(CommandType.SET_HDR), ClientState.ARMED_IDLE)
        assertAccepted(machine.transition(CommandType.START_CAMERA), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.SET_HDR), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.START_RECORDING), ClientState.RECORDING)
        assertTrue(machine.transition(CommandType.SET_HDR) is TransitionResult.Rejected)
    }

    @Test
    fun stabilizationCanChangeWhileCameraIsActiveButNotWhileRecording() {
        val machine = ClientStateMachine(ClientState.ARMED_IDLE)
        assertAccepted(machine.transition(CommandType.SET_STABILIZATION), ClientState.ARMED_IDLE)
        assertAccepted(machine.transition(CommandType.START_CAMERA), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.SET_STABILIZATION), ClientState.CAMERA_ACTIVE)
        assertAccepted(machine.transition(CommandType.START_RECORDING), ClientState.RECORDING)
        assertTrue(machine.transition(CommandType.SET_STABILIZATION) is TransitionResult.Rejected)
    }

    @Test
    fun disarmAlwaysReturnsPairedClientToStandby() {
        val machine = ClientStateMachine(ClientState.RECORDING)
        machine.disarm()
        assertEquals(ClientState.STANDBY, machine.state)
    }

    private fun assertAccepted(result: TransitionResult, expected: ClientState) {
        assertTrue(result is TransitionResult.Accepted)
        assertEquals(expected, (result as TransitionResult.Accepted).state)
    }
}

package com.zepdriver.pinet.vm

import com.zepdriver.pinet.tether.TetherAbility

/* The connect checklist's rules, kept free of Android so they are unit-tested. */

enum class StepStatus {
    /** An earlier step has to finish first. */
    WAITING,

    /** The app is busy with it; nothing for the user to do. */
    WORKING,
    DONE,

    /** Stuck until the user does something; the step shows what. */
    ACTION_NEEDED,
}

enum class TetherPhase {
    /** Nothing tried yet (or nothing to do). */
    IDLE,

    /** Android 11–15: waiting for the user to allow "Modify system settings". */
    NEED_ACCESS,

    /** Asked Android to start tethering; waiting for the interface to get its address. */
    STARTING,

    /** The user has to flip the switch in the system settings. */
    GUIDED,
}

data class TetherDecision(val phase: TetherPhase, val startNow: Boolean = false)

/**
 * What to do about tethering, given what is known. Called on every link change and on resume.
 *
 * @param usable an interface already has an IPv4 address (tethered, or the Pi gave the phone one).
 * @param autoStartTried the app already asked Android once for this cable; it does not nag.
 * @param graceElapsed the cable has been in long enough for the phone to have taken an address
 *   from a Pi that serves DHCP itself. Starting tethering before that would leave two DHCP
 *   servers facing each other.
 */
fun decideTether(
    ability: TetherAbility,
    canWriteSettings: Boolean,
    phase: TetherPhase,
    linkPresent: Boolean,
    usable: Boolean,
    autoStartTried: Boolean,
    graceElapsed: Boolean,
): TetherDecision = when {
    !linkPresent || usable -> TetherDecision(TetherPhase.IDLE)
    !graceElapsed -> TetherDecision(TetherPhase.IDLE)
    ability != TetherAbility.PROGRAMMATIC -> TetherDecision(TetherPhase.GUIDED)
    phase == TetherPhase.STARTING -> TetherDecision(TetherPhase.STARTING)
    autoStartTried -> TetherDecision(TetherPhase.GUIDED)
    !canWriteSettings -> TetherDecision(TetherPhase.NEED_ACCESS)
    else -> TetherDecision(TetherPhase.STARTING, startNow = true)
}

data class ConnectProgress(
    val linkPresent: Boolean,
    val usable: Boolean,
    val tetherPhase: TetherPhase,
    val graceElapsed: Boolean,
    val candidates: Int,
    val scanning: Boolean,
    val hostEntered: Boolean,
    val signingIn: Boolean,
)

data class ConnectSteps(val link: StepStatus, val tether: StepStatus, val find: StepStatus, val signIn: StepStatus)

fun connectSteps(p: ConnectProgress): ConnectSteps = ConnectSteps(
    link = if (p.linkPresent) StepStatus.DONE else StepStatus.WORKING,
    tether = when {
        p.usable -> StepStatus.DONE
        !p.linkPresent -> StepStatus.WAITING
        p.tetherPhase == TetherPhase.NEED_ACCESS || p.tetherPhase == TetherPhase.GUIDED -> StepStatus.ACTION_NEEDED
        else -> StepStatus.WORKING
    },
    find = when {
        p.candidates > 0 -> StepStatus.DONE
        !p.usable -> StepStatus.WAITING
        p.scanning -> StepStatus.WORKING
        else -> StepStatus.ACTION_NEEDED
    },
    signIn = when {
        p.signingIn -> StepStatus.WORKING
        p.candidates > 0 || p.hostEntered -> StepStatus.ACTION_NEEDED
        else -> StepStatus.WAITING
    },
)

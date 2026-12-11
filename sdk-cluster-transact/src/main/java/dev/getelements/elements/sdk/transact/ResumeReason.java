package dev.getelements.elements.sdk.transact;

/**
 * Provides a reason as to why a task was resumed, typically by the the scheduler, but
 * not always.
 */
public enum ResumeReason {

    /**
     * The coroutine was resumed by the the scheduler
     */
    SCHEDULER,

    /**
     * The coroutine was resumed as the part of a network or distributed callback.
     */
    NETWORK,

    /**
     * Indicates that an error condition caused the coroutine to resume.  The re
     */
    ERROR,

    /**
     * The coroutine was manually resumed.
     */
    MANUAL

}

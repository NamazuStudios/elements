package dev.getelements.elements.sdk.transact.unixfs;

import dev.getelements.elements.sdk.model.exception.InternalException;

public class UnixFSChecksumFailureException extends InternalException {

    public UnixFSChecksumFailureException() {}

    public UnixFSChecksumFailureException(String message) {
        super(message);
    }

    public UnixFSChecksumFailureException(String message, Throwable cause) {
        super(message, cause);
    }

    public UnixFSChecksumFailureException(Throwable cause) {
        super(cause);
    }

    public UnixFSChecksumFailureException(String message, Throwable cause, boolean enableSuppression, boolean writableStackTrace) {
        super(message, cause, enableSuppression, writableStackTrace);
    }

}

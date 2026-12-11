package dev.getelements.elements.sdk.transact.exception;

import dev.getelements.elements.sdk.cluster.id.ResourceId;
import dev.getelements.elements.sdk.model.exception.ErrorCode;
import dev.getelements.elements.sdk.model.exception.InternalException;

/**
 * Thrown when attempting an operation on a {@link dev.getelements.elements.sdk.transact.Resource}
 * which has been destroyed.
 */
public class ResourceDestroyedException extends InternalException {

    private ResourceId resourceId;

    public ResourceDestroyedException() {}

    public ResourceDestroyedException(ResourceId resourceId) {
        this.resourceId = resourceId;
    }

    public ResourceId getResourceId() {
        return resourceId;
    }

    @Override
    public ErrorCode getCode() {
        return ErrorCode.NOT_FOUND;
    }

}

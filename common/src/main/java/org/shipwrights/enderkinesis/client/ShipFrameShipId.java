package org.shipwrights.enderkinesis.client;

/** Implemented by VS2's private ShipFrameData through a mixin; holds the id of the ship the frame draws. */
public interface ShipFrameShipId {
    long enderkinesis$getShipId();

    void enderkinesis$setShipId(long id);
}

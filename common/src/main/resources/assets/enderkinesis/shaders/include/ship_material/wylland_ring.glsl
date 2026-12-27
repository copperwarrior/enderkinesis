// VS2 pastes this into vs_applyRegisteredMaterial. shipPos and params.yzw: shipyard, less the claim start in X and Z.
// params.x: ring radius in blocks. ShipFxCurves.wyllandRingGlow has the same math; 5.0 is GRIP_AREA_RADIUS.
float ringDistance = distance(shipPos, params.yzw);
float ringX = ringDistance / 5.0;
if (ringX < 1.0) {
    float ringOff = ringDistance - params.x;
    float ringFall = (1.0 - ringX * ringX) * (1.0 - ringX * ringX);
    color.rgb += vec3(1.0, 0.859, 0.518) * (0.3 * exp(-ringOff * ringOff / 0.2) * ringFall);
}

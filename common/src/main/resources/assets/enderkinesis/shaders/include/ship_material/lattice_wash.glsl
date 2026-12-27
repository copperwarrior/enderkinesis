// VS2 pastes this into vs_applyRegisteredMaterial. shipPos and params.yzw: shipyard, less the claim start in X and Z.
// params.x: ShipFxCurves.packWashTime, the front speed and the seconds since the reveal began. hullWashStrength has the same math.
float washSpeedSteps = floor(params.x / 4.0);
float washSeconds = params.x - washSpeedSteps * 4.0;
float washBehind = washSeconds * washSpeedSteps / 16.0 - distance(shipPos, params.yzw);
float wash = smoothstep(-0.6, 0.3, washBehind) * exp(-max(washBehind, 0.0) / 3.5) * (1.0 - smoothstep(1.3, 2.1, washSeconds));
color.rgb += mix(vec3(0.706, 0.486, 1.0), vec3(0.30, 1.0, 0.55), clamp(washBehind / 4.0, 0.0, 1.0)) * (wash * 0.32);

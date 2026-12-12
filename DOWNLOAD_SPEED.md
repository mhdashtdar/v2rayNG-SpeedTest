# Pre-connection download speed (experimental)
Mobile overflow menu: Download speed: selected server / all visible servers. Disconnect the VPN first. Results are shown in a separate dialog, ordered by measured speed. Cancel closes the dialog and requests cancellation of the existing test service. Ping data is not overwritten. Results are in memory only.

Uses the existing :tasks service and an ephemeral loopback HTTP proxy with explicit outbound routing. HTTPS download from speed.cloudflare.com, up to 5,000,000 payload bytes and approximately 5 seconds of body reading (connection setup and blocking reads may add time). Results are estimates, not sustained bandwidth. Custom full configurations and policy groups are unsupported. Android TV menu is unchanged. No APK is included.

Build verification: attempted `bash gradlew :app:compileDebugKotlin --offline`; Gradle 9.9.3 was not cached and services.gradle.org could not be resolved. Native submodules are empty in the supplied archive. Compile and device tests remain required. Verify normal ping, cancellation, proxy routing, port conflicts, failure handling and protocol compatibility before release.

# Transport Source Tester

A small Android diagnostic app for testing multiple real location request methods independently or at the same time.

Selectable tests:
- Android LocationManager `getCurrentLocation()` using GPS.
- Android LocationManager `getCurrentLocation()` using Network.
- Google Play services Fused `getCurrentLocation()`.
- Android LocationManager `requestLocationUpdates()` using GPS.
- Android LocationManager `requestLocationUpdates()` using Network.
- Google Play services Fused `requestLocationUpdates()`.

Select one, several, or all six tests. Each selected test reports its own result, provider, coordinates, accuracy, altitude, speed, bearing, location timestamp, elapsed realtime, response time, and callback time. Update-based tests stop after their first location so their result can be compared with current-location requests.

The app does not modify KHPAL GPS or SPLS. Internal Android/system-server checkpoints are reported honestly; this ordinary app cannot directly inspect private system-server hooks. A successful result does not by itself prove which internal KHPAL hook or Android system-server transport ran.

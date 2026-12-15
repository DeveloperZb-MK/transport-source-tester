# Transport Source Tester

A small Android diagnostic app for comparing Android LocationManager and Google Play services fused current-location requests, and recording which observations the app can directly verify.

The app does not modify KHPAL GPS or SPLS. Internal Android/system-server checkpoints are reported as unavailable unless separately instrumented; a successful location result does not prove those internal events occurred.

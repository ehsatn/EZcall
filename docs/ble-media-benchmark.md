# GATT audio benchmark

Use the in-app simulated audio test to compare 20 ms and 40 ms downlink packets on the same pair of devices. For iPhone, save the call audio report alongside the Sender's log. For Android Receiver, capture both devices.

```powershell
./tests/ble-media-benchmark.ps1 -SenderSerial SENDER_SERIAL -ReceiverSerial RECEIVER_SERIAL > gatt.log
```

Compare the Sender's `BLE downlink TX` queue and delivery counts with the Receiver's sequence gaps and playout underruns. Repeat the check with a live call for timing under cellular load.

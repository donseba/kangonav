package com.hcn.bluetooth.service;

/**
 * The head unit's Bluetooth hands-free (HFP client) control service, hosted by the firmware app
 * com.hcn.bluetoothservice. Reverse-engineered from the stock radio (see docs/design/README.md).
 *
 * NOTE: the exact method order / signatures must match the firmware's own .aidl for the binder
 * transactions to line up. This is a best-effort scaffold to verify against the real unit; if a
 * call misbehaves on the car, the order here is the first thing to check. Everything is guarded in
 * PhoneController so a mismatch or a missing service degrades to "no phone paired" rather than a
 * crash.
 */
interface IBluetoothHfpclientService {
    /** Dials a phone number through the paired phone. */
    void dial(String number);

    /** Answers an incoming call (flag selects how, per the firmware). */
    void acceptCall(int flag);

    /** Ends / rejects the current call. */
    void hangup();

    /** Sends a DTMF tone (the ASCII code of 0-9, * or #). */
    void sendDTMF(byte code);

    /** Moves call audio between the phone and the head unit. */
    void switchAudio();

    /** Whether call audio is currently routed to the head unit. */
    boolean isAudioConnected();

    /** The number of the last / current call, if the service knows it. */
    String getLastCall();
}

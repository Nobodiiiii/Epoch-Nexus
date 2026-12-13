package com.nobodiiiii.nexus.bridge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class ClientAudioGateTest {
    public static void main(String[] args) {
        Backend source = new Backend(true);
        Backend target = new Backend(false);

        source.gate.update(false, .8f);
        source.expect();
        check(!source.gate.blocksNewSounds(false), "Active client blocked playback");
        check(source.gate.blocksNewSounds(true), "Sound admitted as pause menu opened");

        source.gate.update(true, .8f);
        source.expect("gain=0.0");
        source.gate.update(true, .5f);
        source.expect("gain=0.0");
        source.gate.update(false, .5f);
        source.expect("gain=0.5");
        check(!source.gate.blocksNewSounds(false), "Pause kept blocking after resume");

        check(target.gate.blocksNewSounds(false), "Standby could play before its first tick");
        target.gate.update(false, .5f);
        target.expect("gain=0.0", "stop");
        target.gate.update(false, .5f);
        target.expect("gain=0.0");

        source.ownsAudio = false;
        check(source.gate.blocksNewSounds(false), "Frozen source accepted new playback");
        source.gate.update(false, .5f);
        source.expect("gain=0.0", "stop");

        target.ownsAudio = true;
        check(target.gate.blocksNewSounds(false), "Target played before its queued sounds were cleared");
        target.gate.update(false, .5f);
        target.expect("stop", "gain=0.5");
        check(!target.gate.blocksNewSounds(false), "Resumed target remained silent");
        check(source.gate.blocksNewSounds(false), "Parked source played alongside the target");

        target.ownsAudio = false;
        target.gate.update(false, .5f);
        target.expect("gain=0.0", "stop");
        source.ownsAudio = true;
        source.gate.update(true, .5f);
        source.expect("gain=0.0", "stop");
        check(source.gate.blocksNewSounds(true), "Recovered client bypassed an open pause menu");
        source.gate.update(false, 0f);
        source.expect("gain=0.0");

        target.gate.update(false, .3f, true);
        target.expect("stop", "gain=0.3");
        check(target.gate.allowsSpatial(false) && target.gate.blocksNewSounds(false),
            "A spatial observer must not also play menus and music");
        target.gate.update(true, .3f, true);
        target.expect("gain=0.0");
        check(!target.gate.allowsSpatial(false), "Peer pause must mute spatial playback");
        target.gate.update(false, .2f, true);
        target.expect("gain=0.2");
        target.gate.update(false, .5f);
        target.expect("gain=0.0", "stop");
        check(!target.gate.allowsSpatial(false), "A detached observer retained spatial channels");
        target.gate.update(false, .3f, true);
        target.expect("stop", "gain=0.3");
        target.ownsAudio = true;
        target.gate.update(false, .8f);
        target.expect("stop", "gain=0.8");
        check(!target.gate.blocksNewSounds(false) && !target.gate.allowsSpatial(false),
            "Foreground handoff must restore the local master gain and normal playback");
    }

    private static final class Backend {
        private final List<String> calls = new ArrayList<>();
        private boolean ownsAudio;
        private final ClientAudioGate gate = new ClientAudioGate(() -> ownsAudio,
                gain -> calls.add("gain=" + gain), () -> calls.add("stop"));

        private Backend(boolean ownsAudio) { this.ownsAudio = ownsAudio; }

        private void expect(String... expected) {
            check(calls.equals(Arrays.asList(expected)), "Expected " + Arrays.toString(expected) + ", got " + calls);
            calls.clear();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

package com.elscamera.camera;

import static com.elscamera.camera.ShutterSteps.Step.FOCUS;
import static com.elscamera.camera.ShutterSteps.Step.METER;
import static com.elscamera.camera.ShutterSteps.Step.SHOOT;
import static com.elscamera.camera.ShutterSteps.Step.WAIT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StepsAndClocksTest {
    // CaptureResult's values
    private static final int AF_SCAN = 1, AF_SHARP = 2, AF_ACTIVE = 3, AF_LOCKED = 4, AF_FAILED = 5;
    private static final int AE_SEARCHING = 1, AE_CONVERGED = 2, AE_FLASH = 4, AE_PRECAPTURE = 5;

    @Test
    public void sharpAndLightShootsAtOnce() {
        assertEquals(SHOOT, new ShutterSteps(true, false, true).start(AF_SHARP, AE_CONVERGED, 0));
        assertEquals(SHOOT, new ShutterSteps(false, false, false).start(null, null, 0));
        assertEquals(SHOOT, new ShutterSteps(false, false, false).start(AF_SCAN, AE_FLASH, 0)); // flash is off
    }

    @Test
    public void focusesFirst() {
        ShutterSteps s = new ShutterSteps(true, false, false);
        assertEquals(FOCUS, s.start(AF_SCAN, AE_CONVERGED, 0));
        assertEquals(WAIT, s.next(AF_ACTIVE, AE_CONVERGED, 100));
        assertEquals(SHOOT, s.next(AF_FAILED, AE_CONVERGED, 200)); // not sharp is still a photo
        s = new ShutterSteps(true, false, false);
        s.start(AF_SCAN, AE_CONVERGED, 0);
        assertEquals(SHOOT, s.next(AF_ACTIVE, AE_CONVERGED, 1600)); // never answered
    }

    @Test
    public void flashMeasures() {
        ShutterSteps s = new ShutterSteps(true, false, true);
        assertEquals(FOCUS, s.start(AF_SCAN, AE_FLASH, 0));
        assertEquals(METER, s.next(AF_LOCKED, AE_FLASH, 300));
        assertEquals(WAIT, s.next(AF_LOCKED, AE_FLASH, 330)); // not started yet
        assertEquals(WAIT, s.next(AF_LOCKED, AE_PRECAPTURE, 360));
        assertEquals(WAIT, s.next(AF_LOCKED, AE_SEARCHING, 390));
        assertEquals(SHOOT, s.next(AF_LOCKED, AE_CONVERGED, 700));
        // so fast it was never seen
        s = new ShutterSteps(false, true, false);
        assertEquals(METER, s.start(null, AE_CONVERGED, 0));
        assertEquals(WAIT, s.next(null, AE_CONVERGED, 100));
        assertEquals(SHOOT, s.next(null, AE_CONVERGED, 600));
        // stuck
        s = new ShutterSteps(false, true, false);
        s.start(null, AE_CONVERGED, 0);
        assertEquals(WAIT, s.next(null, AE_PRECAPTURE, 2900));
        assertEquals(SHOOT, s.next(null, AE_PRECAPTURE, 3100));
    }

    @Test
    public void frameClocks() {
        long hour = 3600000000L;
        FrameClock c = new FrameClock();
        assertEquals(5000000, c.toNano(5000000, 5010000, 5010000 + hour));
        c = new FrameClock(); // stamped with the clock that runs while asleep
        assertEquals(5000000, c.toNano(5000000 + hour, 5010000, 5010000 + hour));
        assertEquals(5033333, c.toNano(5033333 + hour, 0, 0));
        assertEquals(5033334, c.toNano(5033333 + hour, 0, 0)); // twice the same: still goes up
        c = new FrameClock(); // starts at nought
        assertEquals(5010000, c.toNano(0, 5010000, 5010000 + hour));
        assertTrue(c.describe(), c.describe().startsWith("its own"));
    }

    @Test
    public void soundFollowsTheMicrophone() {
        SoundClock c = new SoundClock(48000);
        long at = 1000000;
        long last = -1;
        double block = 1024 * 1e6 / 48000;
        // a microphone that runs 0.01% slow, read late now and then, for ten minutes
        int blocks = 28125;
        for(int i = 0; i < blocks; i++) {
            long real = Math.round(at + i * block * 1.0001) + (i % 50 == 0 ? 30000 : 0);
            assertEquals(0, c.silenceBefore(real));
            long t = c.stamp(1024, real);
            assertTrue(t > last);
            last = t;
        }
        assertEquals(at + (blocks - 1) * block * 1.0001, last, 15000);
        assertEquals(0, c.addedMs());
    }

    @Test
    public void wrongMicrophoneClock() {
        long now = 90000000, block = 1024 * 1000000L / 48000;
        assertEquals(now - block - 40000, SoundClock.recordedAt(now - block - 40000, now, 1024, 48000, 1000000)); // waited a little
        assertEquals(now - 1200000, SoundClock.recordedAt(now - 1200000, now, 1024, 48000, 1000000)); // the phone was busy
        assertEquals(now - block, SoundClock.recordedAt(now + 5000000, now, 1024, 48000, 1000000)); // in the future
        assertEquals(now - block, SoundClock.recordedAt(now - 30000000, now, 1024, 48000, 1000000));
        assertEquals(now - block, SoundClock.recordedAt(-1, now, 1024, 48000, 1000000));
    }

    @Test
    public void lostSoundBecomesSilence() {
        SoundClock c = new SoundClock(48000);
        assertEquals(0, c.silenceBefore(0));
        assertEquals(0, c.stamp(4800, 0));
        // two seconds are missing: added once that is certain
        int silence = 0;
        long t = 2100000;
        for(int i = 0; i < 5; i++) {
            int s = c.silenceBefore(t);
            if( s > 0 )
                c.stamp(s, -1);
            silence += s;
            c.stamp(4800, t);
            t += 100000;
        }
        assertEquals(96000, silence, 200);
        assertEquals(2000, c.addedMs(), 5);
        // one late reading isn't a gap
        assertEquals(0, c.silenceBefore(t + 200000));
        c.stamp(4800, t + 200000);
        assertEquals(0, c.silenceBefore(t + 100000));
    }
}

package io.github.sunzhejian.wxseat;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SeatLogicTest {
    @Test public void panProfilesAndFallback() {
        SeatLogic.PanProfile steady = SeatLogic.panProfile(0);
        assertEquals("稳健防漏（推荐）", steady.label());
        assertTrue(steady.lowerRatio() - steady.upperRatio() < 0.40f);
        assertTrue(steady.holdMs() >= 100L);
        assertEquals(steady, SeatLogic.panProfile(-1));
        assertEquals(steady, SeatLogic.panProfile(99));
        assertEquals(3, SeatLogic.panLabels().length);
    }

    @Test public void easeOutTrajectoryEndsAtTargetAndDecelerates() {
        int[] ys = SeatLogic.panTrajectory(800, 400, 12);
        assertEquals(12, ys.length);
        assertEquals(400, ys[ys.length - 1]);
        int firstStep = Math.abs(ys[0] - 800);
        int lastStep = Math.abs(ys[11] - ys[10]);
        assertTrue(firstStep > lastStep);
    }

    @Test public void chooseDragXSkipsSeatOverlap() {
        List<SeatLogic.Box> seats = List.of(new SeatLogic.Box(650, 780, 710, 840));
        int x = SeatLogic.chooseDragX(0, 1000, 810, seats, 4);
        assertEquals(500, x);
    }

    @Test public void viewSettledAndMovedFilterJitter() {
        Map<String, SeatLogic.Box> a = new LinkedHashMap<>();
        a.put("1", new SeatLogic.Box(10, 100, 50, 140));
        a.put("2", new SeatLogic.Box(70, 100, 110, 140));

        Map<String, SeatLogic.Box> jitter = new LinkedHashMap<>();
        jitter.put("1", new SeatLogic.Box(11, 102, 51, 142));
        jitter.put("2", new SeatLogic.Box(70, 101, 110, 141));

        Map<String, SeatLogic.Box> shifted = new LinkedHashMap<>();
        shifted.put("1", new SeatLogic.Box(10, 125, 50, 165));
        shifted.put("2", new SeatLogic.Box(70, 125, 110, 165));

        Map<String, SeatLogic.Box> newSeats = new LinkedHashMap<>();
        newSeats.put("2", new SeatLogic.Box(70, 100, 110, 140));
        newSeats.put("3", new SeatLogic.Box(70, 200, 110, 240));

        assertTrue(SeatLogic.viewSettled(a, jitter, 2));
        assertFalse(SeatLogic.viewSettled(a, shifted, 2));
        assertFalse(SeatLogic.viewMoved(a, jitter, 10));
        assertTrue(SeatLogic.viewMoved(a, shifted, 10));
        assertTrue(SeatLogic.viewMoved(a, newSeats, 10));
    }
}

package com.portfolio.hrpayroll.common;

/** Reads the rehearsal marker (read-only for the application). Returns null when there is no marker. */
@FunctionalInterface
public interface RehearsalMarkerSource {
    RehearsalTime.Marker load();
}

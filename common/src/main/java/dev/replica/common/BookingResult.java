package dev.replica.common;

import java.util.List;
import java.util.Map;

/**
 * Booking outcome. A PKO already booked for (refId, eventStatus) is left out of the map,
 * so replaying a request returns an empty map and changes nothing.
 */
public record BookingResult(String refId, String eventStatus, Map<String, List<Long>> postedTxIdsByPko) {
}

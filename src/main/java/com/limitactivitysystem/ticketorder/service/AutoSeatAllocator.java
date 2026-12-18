package com.limitactivitysystem.ticketorder.service;

import com.limitactivitysystem.activity.model.SessionSeat;
import com.limitactivitysystem.ticketorder.exception.TicketOrderErrorCode;
import com.limitactivitysystem.ticketorder.exception.TicketOrderException;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Pure candidate selection. SeatAllocator holds all Zone locks before calling this component. */
@Component
public class AutoSeatAllocator {
    private static final Comparator<SessionSeat> PRIORITY = Comparator.comparing(SessionSeat::getAllocationPriority)
            .thenComparing(SessionSeat::getRowNo).thenComparing(SessionSeat::getSeatNo)
            .thenComparing(SessionSeat::getSeatId);
    private record Position(Long zoneId, int row, int seat) { }

    public List<SessionSeat> select(List<SessionSeat> available, int quantity, boolean acceptNonAdjacent) {
        var ordered = available.stream().filter(seat -> "AVAILABLE".equals(seat.getAllocationStatus()))
                .sorted(PRIORITY).toList();
        if (quantity <= 0 || ordered.size() < quantity) { throw unsatisfied(); }
        Map<Position, SessionSeat> positions = new HashMap<>();
        ordered.forEach(seat -> positions.put(new Position(seat.getZoneId(), seat.getRowNo(), seat.getSeatNo()), seat));
        for (SessionSeat start : ordered) {
            if ((long) start.getSeatNo() + quantity - 1 > Integer.MAX_VALUE) { continue; }
            var block = new java.util.ArrayList<SessionSeat>(quantity);
            for (int offset = 0; offset < quantity; offset++) {
                SessionSeat next = positions.get(new Position(start.getZoneId(), start.getRowNo(), start.getSeatNo() + offset));
                if (next == null) { break; }
                block.add(next);
            }
            if (block.size() == quantity) { return List.copyOf(block); }
        }
        if (acceptNonAdjacent) { return List.copyOf(ordered.subList(0, quantity)); }
        throw new TicketOrderException(TicketOrderErrorCode.ADJACENT_SEATS_UNAVAILABLE,
                "No adjacent seats satisfy the saved order preference");
    }

    @FunctionalInterface
    interface PageReader {
        List<SessionSeat> read(int offset, int limit);
    }

    /** Per locked zone, scoped to one allocation. Pages share the SQL priority order. */
    final class Candidates {
        private final PageReader reader;
        private final List<SessionSeat> ordered = new java.util.ArrayList<>();
        private final Map<Position, SessionSeat> positions = new HashMap<>();
        private int limit;
        private boolean complete;

        Candidates(PageReader reader, boolean singleTicket) {
            this.reader = reader;
            this.limit = singleTicket ? 1 : 16;
        }

        List<SessionSeat> select(int quantity, boolean acceptNonAdjacent, java.util.Set<Long> used) {
            if (quantity <= 0) { throw unsatisfied(); }
            while (!complete) {
                var page = reader.read(ordered.size(), limit);
                complete = page.size() < limit;
                ordered.addAll(page);
                for (var seat : page) {
                    positions.put(new Position(seat.getZoneId(), seat.getRowNo(), seat.getSeatNo()), seat);
                }
                // A missing neighbour may have a lower priority and appear on a later page.
                // Until exhaustion only the first unused start can be decided unconditionally.
                var first = ordered.stream().filter(seat -> !used.contains(seat.getSeatId())).findFirst();
                if (first.isPresent()) {
                    var match = block(first.get(), quantity, used);
                    if (!match.isEmpty()) { return match; }
                }
                // Geometric growth bounds the total skipped rows even for highly fragmented zones.
                limit = (int) Math.min(Integer.MAX_VALUE, 2L * limit);
            }
            var remaining = ordered.stream().filter(seat -> !used.contains(seat.getSeatId())).toList();
            if (remaining.size() < quantity) { throw unsatisfied(); }
            for (var start : remaining) {
                var match = block(start, quantity, used);
                if (!match.isEmpty()) { return match; }
            }
            if (acceptNonAdjacent) { return List.copyOf(remaining.subList(0, quantity)); }
            throw new TicketOrderException(TicketOrderErrorCode.ADJACENT_SEATS_UNAVAILABLE,
                    "No adjacent seats satisfy the saved order preference");
        }

        private List<SessionSeat> block(SessionSeat start, int quantity, java.util.Set<Long> used) {
            if ((long) start.getSeatNo() + quantity - 1 > Integer.MAX_VALUE || quantity > ordered.size()) {
                return List.of();
            }
            var result = new java.util.ArrayList<SessionSeat>();
            for (int n = 0; n < quantity; n++) {
                var next = positions.get(new Position(start.getZoneId(), start.getRowNo(), start.getSeatNo() + n));
                if (next == null || used.contains(next.getSeatId())) { return List.of(); }
                result.add(next);
            }
            return List.copyOf(result);
        }
    }

    private TicketOrderException unsatisfied() {
        return new TicketOrderException(TicketOrderErrorCode.SEAT_REQUIREMENT_NOT_SATISFIED,
                "Available seats cannot satisfy the saved seat requirements");
    }
}

-- Match the full candidate ordering, including priority ties. Retain the original filter prefix.
ALTER TABLE session_seat
    DROP INDEX idx_seat_zone_availability_priority,
    ADD INDEX idx_seat_zone_availability_priority
        (zone_id, allocation_status, allocation_priority, row_no, seat_no, seat_id);

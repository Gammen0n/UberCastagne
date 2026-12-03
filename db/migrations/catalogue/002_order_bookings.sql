ALTER TABLE booking_requests ADD COLUMN request_hash text;
ALTER TABLE booking_requests
  ADD CONSTRAINT accepted_bookings_do_not_overlap
  EXCLUDE USING gist (fighter_id WITH =, fight_period WITH &&) WHERE (status = 'ACCEPTED');

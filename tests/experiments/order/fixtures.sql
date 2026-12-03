\connect catalogue
UPDATE fighters SET user_id = 'fighter-one' WHERE id = 'f0000000-0000-4000-8000-000000000001';
UPDATE fighters SET user_id = 'fighter-two' WHERE id = 'f0000000-0000-4000-8000-000000000004';
\connect orders
UPDATE referees SET user_id = 'referee-one' WHERE id = 'e0000000-0000-4000-8000-000000000001';

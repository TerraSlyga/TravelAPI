SELECT pg_create_physical_replication_slot(s)
FROM unnest(ARRAY[:'rep_slot', :'rep_slot_2']) AS s
WHERE s <> ''
  AND NOT EXISTS (SELECT 1 FROM pg_replication_slots WHERE slot_name = s);

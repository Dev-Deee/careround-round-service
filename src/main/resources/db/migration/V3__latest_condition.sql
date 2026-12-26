-- The latest review of each patient of a ward.
CREATE INDEX IF NOT EXISTS ix_round_patient_reviews_patient_reviewed ON round_patient_reviews (patient_id, reviewed_at DESC);

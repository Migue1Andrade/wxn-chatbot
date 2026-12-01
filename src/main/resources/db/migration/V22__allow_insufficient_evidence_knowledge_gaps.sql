ALTER TABLE knowledge_gaps DROP CONSTRAINT knowledge_gaps_reason_check;

ALTER TABLE knowledge_gaps
    ADD CONSTRAINT knowledge_gaps_reason_check
    CHECK (reason IN ('NO_SOURCE', 'INSUFFICIENT_EVIDENCE'));

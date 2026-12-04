-- Apply once to an existing BTS database, after 081-behavior-event-metadata-keys.sql.
-- Do not rerun the complete schema.sql on an existing DB.
-- Adds read-only generated columns for the attempt fields that concert statistics read (attempt ID, stage, status,
-- sequence) and one index that holds them together with the concert ID, user and occurred_at. Concert statistics
-- then answer from the index alone instead of opening the metadata JSON of every attempt event of the concert.
-- No stored value changes and query results stay the same.
-- The columns are VIRTUAL: adding them is instant. CREATE INDEX reads behavior_event once and runs online
-- (reads and writes continue). Run it outside peak time on a large table and back up first.
ALTER TABLE `behavior_event`
  ADD COLUMN `meta_attempt_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.attemptId')), 128)) VIRTUAL COMMENT '조회용 metadata.attemptId 앞 128자(자동 계산, 직접 쓰지 않음). 예매 시도 이벤트는 UUID(36자)만 저장된다',
  ADD COLUMN `meta_stage` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.stage')), 64)) VIRTUAL COMMENT '조회용 metadata.stage 앞 64자(자동 계산, 직접 쓰지 않음). 예매 시도 단계',
  ADD COLUMN `meta_status` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.status')), 64)) VIRTUAL COMMENT '조회용 metadata.status 앞 64자(자동 계산, 직접 쓰지 않음). 예매 시도 상태',
  ADD COLUMN `meta_sequence` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.sequence')), 32)) VIRTUAL COMMENT '조회용 metadata.sequence 앞 32자(자동 계산, 직접 쓰지 않음). 시도 안의 순번을 문자열로 담는다. 비교할 때 CAST(... AS UNSIGNED)';

CREATE INDEX `behavior_event_index_22` ON `behavior_event` (`service_id`, `event_type`, `meta_concert_id`, `user_id`, `meta_attempt_id`, `meta_sequence`, `meta_stage`, `meta_status`, `occurred_at`);

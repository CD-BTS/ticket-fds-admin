-- Apply once to an existing BTS database (#81). Do not rerun the complete schema.sql on an existing DB.
-- Adds read-only generated columns for the metadata values that BTS compares (payment identifier, IP, concert ID)
-- and indexes them, so card sharing / IP density / recent IP attempts / concert statistics stop scanning every
-- event of a service. No stored value changes and query results stay the same.
-- The columns are VIRTUAL: adding them is instant. Each CREATE INDEX reads behavior_event once and runs online
-- (reads and writes continue). Run it outside peak time on a large table and back up first.
ALTER TABLE `behavior_event`
  ADD COLUMN `meta_payment_identifier` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.paymentIdentifier')), 128)) VIRTUAL COMMENT '조회용 metadata.paymentIdentifier 앞 128자(자동 계산, 직접 쓰지 않음). 일치 조건은 원문 비교로 다시 확인',
  ADD COLUMN `meta_ip_address` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.ipAddress')), 128)) VIRTUAL COMMENT '조회용 metadata.ipAddress 앞 128자(자동 계산, 직접 쓰지 않음). 일치 조건은 원문 비교로 다시 확인',
  ADD COLUMN `meta_concert_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin GENERATED ALWAYS AS (left(json_unquote(json_extract(`metadata`, '$.concertId')), 128)) VIRTUAL COMMENT '조회용 metadata.concertId 앞 128자(자동 계산, 직접 쓰지 않음). 일치 조건은 원문 비교로 다시 확인';

CREATE INDEX `behavior_event_index_19` ON `behavior_event` (`service_id`, `event_type`, `meta_payment_identifier`, `occurred_at`);
CREATE INDEX `behavior_event_index_20` ON `behavior_event` (`service_id`, `event_type`, `meta_ip_address`, `occurred_at`);
CREATE INDEX `behavior_event_index_21` ON `behavior_event` (`service_id`, `event_type`, `meta_concert_id`);

-- 슬라이드 배경. 정하지 않은 슬라이드는 NULL이고 기존 행은 그대로 둔다
ALTER TABLE slides ADD COLUMN background JSON NULL;

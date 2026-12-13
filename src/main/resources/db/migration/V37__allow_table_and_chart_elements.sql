-- 슬라이드 요소 종류에 표와 차트를 더한다. 차트는 다음 작업에서 쓰고 기존 행은 바꾸지 않는다
ALTER TABLE slide_elements
    DROP CHECK slide_elements_type_check,
    ADD CONSTRAINT slide_elements_type_check CHECK (type IN ('text', 'shape', 'image', 'table', 'chart'));

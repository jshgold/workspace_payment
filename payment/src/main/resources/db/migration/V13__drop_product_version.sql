-- 낙관적 락(@Version)을 쓰지 않기로 해서 V2에서 추가한 버전 컬럼을 제거한다. (phase-05 5-1)
ALTER TABLE product
    DROP COLUMN version;

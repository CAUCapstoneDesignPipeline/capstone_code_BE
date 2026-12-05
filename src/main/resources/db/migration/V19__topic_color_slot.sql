-- 주제 색 칸 번호(#204). 앱의 24색 팔레트 번호이며 색상 값은 저장하지 않는다(테마마다 같은 칸의 색이 다르다).
-- 최상위 주제만 값을 가진다. 기존 행은 NULL로 두고, 앱이 그 브라우저에 기억한 칸을 한 번 올려 보낸다.
-- 사용자가 다른 주제와 같은 색을 고를 수 있어 UNIQUE가 아니다.
ALTER TABLE topic ADD COLUMN color_slot smallint;
ALTER TABLE topic ADD CONSTRAINT topic_color_slot_range CHECK (color_slot IS NULL OR color_slot BETWEEN 1 AND 24);
ALTER TABLE topic ADD CONSTRAINT topic_color_slot_root CHECK (color_slot IS NULL OR parent_id IS NULL);

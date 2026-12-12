-- 검증되지 않은 네이버 이메일이 차지한 대표 이메일을 비운다. 주소는 auth_identities.email에 남는다
UPDATE users u
JOIN auth_identities i ON i.user_id = u.id AND i.provider = 'naver' AND i.email_verified = FALSE AND i.email = u.primary_email
SET u.primary_email = NULL
WHERE NOT EXISTS (
    SELECT 1 FROM auth_identities v
    WHERE v.user_id = u.id AND v.email_verified = TRUE AND v.email = u.primary_email
);

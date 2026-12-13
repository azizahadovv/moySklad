-- 🕵️ Qarz hisobini tuzatish (2026-12-12, docs/superpowers/specs/2026-12-12-qarz-hisobi-tuzatish-design.md §7):
-- otgruzkaga qaytarish summasi, balans chegarasi (cap), yopilish turi va tuzatish belgisi maydonlari.
-- Mavjud YOPILDI/BEKOR/TOLANGAN qatorlarga close_kind bir martalik to'ldiriladi; cap_at bo'sh qoladi (qayta ochilmaydi).
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS return_sum   BIGINT NOT NULL DEFAULT 0;  -- so'm, o'tkazilgan qaytarishlar
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS returns_n    INT    NOT NULL DEFAULT 0;
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS returns_key  VARCHAR(600);                -- href'lar hash — qayta o'qish kerakmi
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS payments_n   INT    NOT NULL DEFAULT 0;   -- O7 matni uchun
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS balance_cap  BIGINT;                      -- null = chegara qo'llanmagan
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS unlinked_sum BIGINT NOT NULL DEFAULT 0;
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS cap_at       TIMESTAMPTZ;
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS close_kind   VARCHAR(12);                 -- TOLOV|BALANS|QAYTARISH|QOLDA|BEKOR
ALTER TABLE shipments ADD COLUMN IF NOT EXISTS closed_by_fix BOOLEAN NOT NULL DEFAULT false;

UPDATE shipments SET close_kind = CASE
  WHEN control_status = 'BEKOR' THEN 'BEKOR'
  WHEN control_status = 'YOPILDI' AND closed_by IS NOT NULL THEN 'QOLDA'
  WHEN control_status = 'YOPILDI' AND close_reason LIKE '%balansi 0%' THEN 'BALANS'
  WHEN control_status = 'YOPILDI' THEN 'TOLOV'
  WHEN control_status = 'TOLANGAN' AND payed_sum >= sum THEN 'TOLOV'
  WHEN control_status = 'TOLANGAN' THEN 'BALANS' END
WHERE close_kind IS NULL AND control_status IN ('BEKOR','YOPILDI','TOLANGAN');

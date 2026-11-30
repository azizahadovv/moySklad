-- 📒 B5 (2026-11-29, tahlil/ADESK-MOYSKLAD-SOLISHTIRISH-2026-11-29.md E9/E6): statya Adesk'niki.
-- MoySklad «Статья расходов» (id bo'yicha, nomi o'zgarsa ham) → Adesk statyasi. Birinchi to'ldirish nom bo'yicha,
-- keyin Adesk egasi panelda («🏷 Statyalar jadvali») o'zgartiradi. Statya va kontragent faqat Adesk operatsiyasi YARATILGANDA
-- qo'yiladi; keyingi yangilashda yuborilmaydi — Adesk'dagi tasnif saqlanadi.
CREATE TABLE IF NOT EXISTS adesk_cat_map (
    ms_expense_item_id VARCHAR(64)  PRIMARY KEY,
    ms_name            VARCHAR(300),
    adesk_category_id  BIGINT,
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Pul hujjati yaratilgandagi (oxirgi ko'rilgan) MoySklad statyasi: keyin MoySklad'da o'zgarsa Adesk'ka ko'chirilmaydi,
-- faqat kunlik hisobotda «MS'da statya o'zgardi: №…, eski → yangi» bo'lib ko'rsatiladi.
ALTER TABLE adesk_link ADD COLUMN IF NOT EXISTS ms_cat VARCHAR(64);

-- Adesk operatsiyasi yaratilganda (yoki bog'langanda) unga qo'yilgan statya: Adesk'da qo'lda o'zgartirilsa solishtirish farq
-- ko'rsatmaydi (ms_cat bo'yicha sanaladi), kunlik hisobotda faqat «Adesk'да статьяси ўзгартирилган: N та» qatori chiqadi.
ALTER TABLE adesk_link ADD COLUMN IF NOT EXISTS ad_cat BIGINT;

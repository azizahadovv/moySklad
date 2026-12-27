package uz.kassa.bot.handlers;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import uz.kassa.bot.Sender;
import uz.kassa.domain.AppUser;
import uz.kassa.service.AuditService;
import uz.kassa.service.adesk.AdeskBalanceService;
import uz.kassa.service.adesk.AdeskConfig;
import uz.kassa.service.adesk.AdeskDebtService;
import uz.kassa.service.adesk.AdeskDebtService.*;
import uz.kassa.service.adesk.AdeskOpeningService;
import uz.kassa.service.adesk.AdeskRun;
import uz.kassa.service.adesk.AdeskPayFixService;
import uz.kassa.service.adesk.AdeskRunner;
import uz.kassa.service.adesk.AdeskServiceCostService;
import uz.kassa.webapp.ExcelReportService;
import uz.kassa.webapp.ExcelReportService.SheetDef;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static uz.kassa.bot.Keyboards.*;
import static uz.kassa.bot.TextUtil.esc;
import static uz.kassa.bot.TextUtil.fmtTiyin;

/**
 * 💳 Eski qarzlar (📒 Adesk → ⚙️ Sozlamalar): boshlang'ich qarzlarni bosqichma-bosqich o'tkazish — hisoblash va jami tekshiruvi →
 * bitta sinov yozuvi → qolgani; korrektirovkalar (yoqish/o'chirish); ortga qaytarish. Kirish huquqi AdeskHandler'da (SuperAdmin).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdeskDebtPanel {

    private static final String BACK = "a:addb", COST = "a:addb:sc", STOCK = "a:addb:st", LEVEL = "a:addb:lv";
    private static final String RULE = "━━━━━━━━━━━━━━━━━━━━";
    private static final DateTimeFormatter DF = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final Sender sender;
    private final AdeskConfig cfg;
    private final AdeskRunner runner;
    private final AdeskDebtService debts;
    private final AdeskBalanceService balance;
    private final AdeskServiceCostService costs;
    private final AdeskPayFixService pays;
    private final uz.kassa.service.adesk.AdeskSyncService sync;
    private final uz.kassa.service.adesk.AdeskStockDocService stock;
    private final uz.kassa.service.adesk.AdeskBatchService batches;
    private final uz.kassa.service.adesk.AdeskLevelService level;
    private final AuditService audit;
    private final ExcelReportService excel;

    public void callback(AppUser u, String arg, long chatId, int msgId) {
        switch (arg == null ? "" : arg.trim()) {
            case "bal" -> balanceReport(u, chatId);
            case "pa" -> agentScreen(chatId, msgId);
            case "pal" -> agentList(chatId);
            case "par" -> sender.send(chatId, runner.requestRun(true, chatId) ? "⏳ To'liq sinxron boshlandi. Tugagach «📋 Ro'yxat» ni bosing." : "⏳ Sinxron yurmoqda — tugagach qayta bosing.");
            case "pay" -> {
                var l = sync.agentDiffs();
                if (l == null) { sender.send(chatId, "❗️ Avval «🔄 Tekshirish» ni bosing.", agentBack()); return; }
                sender.edit(chatId, msgId, "👤 <b>To'lov egalarini almashtirish</b>\n\nAdesk'dagi <b>" + l.size() + "</b> ta to'lovning kontragenti MoySklad'dagiga almashadi. Summa, sana va statya o'zgarmaydi. Avval bittasi yozilib tekshiriladi. Eski egalar ro'yxati Excel'da yuboriladi, saqlab qo'ying.\n\n"
                        + "Keyin MoySklad'da egasi almashsa, har to'liq sinxronda Adesk'da ham almashadi. Adesk'da qo'lda almashtirilgan kontragent ham MoySklad'dagiga qaytadi.\n\nYoqilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, yoqilsin", "a:addb:payy"), btn("❌ Yo'q", "a:addb:pa")))));
            }
            case "payy" -> {
                if (sync.agentDiffs() == null) { sender.send(chatId, "❗️ Avval «🔄 Tekshirish» ni bosing.", agentBack()); return; }
                if (!sync.agentDiffs().isEmpty()) agentList(chatId);   // eski egalar ro'yxati — qaytarish kerak bo'lsa shu fayldan
                cfg.setPayAgents(true);
                audit.log(u.getId(), "ADESK_EGASI", "settings", null, "to'lov egalari=1");
                sender.send(chatId, runner.requestRun(true, chatId) ? "⏳ Yoqildi, to'liq sinxron boshlandi. Natija shu yerga keladi." : "✅ Yoqildi — keyingi to'liq sinxronda almashadi.");
                agentScreen(chatId, msgId);
            }
            case "pax" -> {
                cfg.setPayAgents(false);
                audit.log(u.getId(), "ADESK_EGASI", "settings", null, "to'lov egalari=0");
                agentScreen(chatId, msgId);
            }
            case "lv" -> levelScreen(chatId, msgId);
            case "lvp" -> levelPlan(chatId);
            case "lv1" -> job(chatId, "tenglik sinovi", r -> {
                Boolean seen = level.trial(r);
                if (seen == null) { sender.send(chatId, "ℹ️ Sinov yozuvi Adesk'da turibdi. Avval balansni tekshiring.", levelTrialKb()); return; }
                audit.log(u.getId(), "ADESK_TENGLIK", "settings", null, "sinov yozildi");
                sender.send(chatId, "🧪 <b>Sinov yozuvi Adesk'ka yozildi</b>\n\nSana: " + cfg.today().format(DF) + " · summa: <b>−1</b> so'm\n" + (seen ? "Adesk minusni saqladi." : "Adesk javobida summa ko'rinmadi.") + "\n\nAdesk → Баланс da shu oyning Пассивы summasi 1 so'mga oshishi, qolgan qatorlar o'zgarmasligi kerak. Tekshirgach sinovni olib tashlang.", levelTrialKb());
            });
            case "lvd" -> job(chatId, "tenglik sinovini olib tashlash", r -> {
                boolean ok = level.removeTrial(r);
                audit.log(u.getId(), "ADESK_TENGLIK", "settings", null, "sinov olib tashlandi: " + ok);
                sender.send(chatId, ok ? "✅ Sinov yozuvi olib tashlandi." : "⚠️ Sinov yozuvi o'chmadi, qayta bosing.", levelBack());
            });
            case "lva" -> {
                if (!levelTried(chatId)) return;
                sender.edit(chatId, msgId, "🟰 <b>Tenglikni avtomatik saqlash</b>\n\n" + cfg.levelFrom().format(DF) + " dan boshlab yangi оприходование va qarz korrektirovkasi Adesk'ka o'z sanasida yoziladi. Shu summaga Adesk'dagi foyda ham o'zgaradi. MoySklad'da bunday foyda yo'q, ikkala foyda shuncha farq qiladi.\n\n"
                        + "MoySklad, tovar narxlari va sotuv summalari o'zgarmaydi. Avval yozilgan eski hujjat o'zgartirilsa, «Собрать заново» baribir kerak bo'ladi.\n\nYoqilsinmi?", inline(List.of(irow(btn("✅ Ha, yoqilsin", "a:addb:lvy"), btn("❌ Yo'q", LEVEL)))));
            }
            case "lvy" -> {
                if (!levelTried(chatId)) return;
                cfg.setLevel(true);
                audit.log(u.getId(), "ADESK_TENGLIK", "settings", null, "tenglik=1");
                levelScreen(chatId, msgId);
            }
            case "lvr" -> {
                if (!cfg.level()) { sender.send(chatId, "❗️ Avval «🟢 Yoqish» ni bajaring.", levelBack()); return; }
                cfg.setLevelRound(!cfg.levelRound());
                audit.log(u.getId(), "ADESK_TENGLIK", "settings", null, "tiyinlar=" + (cfg.levelRound() ? 1 : 0));
                levelScreen(chatId, msgId);
            }
            case "lvx" -> {
                cfg.setLevel(false);
                audit.log(u.getId(), "ADESK_TENGLIK", "settings", null, "tenglik=0");
                levelScreen(chatId, msgId);
            }
            case "st" -> stockScreen(chatId, msgId);
            case "stp" -> stockPlan(chatId);
            case "st1" -> stockTrial(u, chatId);
            case "sta" -> {
                if (!stockTried(chatId)) return;
                sender.edit(chatId, msgId, "📦 <b>Ombor hujjatlarini Adesk'ka yozish</b>\n\n" + cfg.start().format(DF) + " dan beri hamma списание va оприходование yoziladi. Keyin yangi, o'zgargan va o'chirilganlari har sinxronda o'zi yangilanadi.\n\n"
                        + "Oldingi oylar foydasi ham o'zgaradi.\n\nYozilsinmi?", inline(List.of(irow(btn("✅ Ha, yozilsin", "a:addb:sty"), btn("❌ Yo'q", STOCK)))));
            }
            case "sty" -> { if (stockTried(chatId)) stockApply(u, chatId); }
            case "stm" -> minusPlan(chatId);
            case "stmy" -> {
                if (!cfg.stockDocs()) { sender.send(chatId, "❗️ Avval «✅ Hammasi» ni bajaring.", stockBack()); return; }
                cfg.setStockMinus(true);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "minuslar=1");
                stockApply(u, chatId);
            }
            case "stmo" -> sender.edit(chatId, msgId, "➖ <b>Minus tuzatishni o'chirish</b>\n\nMinusni yopgan tovarlar Adesk omboriga qaytadi va ortiqcha bo'lib turadi.\n\nO'chirilsinmi?",
                    inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addb:stmx"), btn("❌ Yo'q", STOCK)))));
            case "stmx" -> {
                cfg.setStockMinus(false);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "minuslar=0");
                if (cfg.stockDocs()) stockApply(u, chatId); else stockScreen(chatId, msgId);
            }
            case "srm" -> returnPlan(chatId);
            case "sr1" -> job(chatId, "qaytgan tovar sinovi", r -> {
                if (!cfg.stockDocs()) { sender.send(chatId, "❗️ Avval «✅ Hammasi» ni bajaring.", stockBack()); return; }
                var x = stock.trialReturn(r);
                if (x == null) { sender.send(chatId, "ℹ️ Sinov yozuvi Adesk'da turibdi. Avval uni tekshiring.", stockBack()); return; }
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "qaytgan tovar sinovi: №" + x.number());
                sender.send(chatId, "🧪 <b>Sinov yozuvi Adesk'ka yozildi</b>\n\nВозврат №" + esc(x.number()) + " · " + x.date().format(DF) + " · tannarxi <b>" + sum(x.tiyin())
                        + "</b> so'm\n\nAdesk → Баланс da shu oydan boshlab Запасы va foyda shu summaga oshishi, Активы va Пассивы farqi o'zgarmasligi kerak.",
                        inline(List.of(irow(btn("🗑 O'chirish", "a:addb:sro"), btn("⬅️ Orqaga", STOCK)))));
            });
            case "sra" -> {
                if (!returnsTried(chatId)) return;
                sender.edit(chatId, msgId, "↩️ <b>Qaytgan tovarni Adesk omboriga kiritish</b>\n\nOy oxirida omborda qolgan qaytarishlar tannarxi bilan yoziladi. Foyda shu tannarxga oshadi, Adesk'da Выручка ham shuncha ko'p ko'rinadi. Keyingilari har to'liq sinxronda o'zi yoziladi.\n\nYozilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, yozilsin", "a:addb:sry"), btn("❌ Yo'q", STOCK)))));
            }
            case "sry" -> {
                if (!returnsTried(chatId)) return;
                cfg.setStockReturns(true);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "qaytgan tovar=1");
                stockApply(u, chatId);
            }
            case "sro" -> sender.edit(chatId, msgId, "🗑 <b>Qaytgan tovar yozuvlarini olib tashlash</b>\n\nBot yozgan <b>" + stock.returnsCount() + "</b> ta qaytarish Adesk omboridan olinadi, avtomatik yozish ham o'chadi.\n\nO'chirilsinmi?",
                    inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addb:srx"), btn("❌ Yo'q", STOCK)))));
            case "srx" -> job(chatId, "qaytgan tovar yozuvlarini o'chirish", r -> {
                int[] c = stock.removeReturns(r);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "qaytgan tovar=0, o'chirildi " + c[0] + ", xato " + c[1]);
                sender.send(chatId, (c[1] > 0 ? "⚠️" : "✅") + " O'chirildi: <b>" + c[0] + "</b> ta yozuv" + (c[1] > 0 ? " · o'chmadi: <b>" + c[1] + "</b> ta, qayta bosing" : ""), stockBack());
            });
            case "sbm" -> batchPlan(chatId);
            case "sb1" -> job(chatId, "boshlang'ich son sinovi", r -> {
                var l = batches.trial(r);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "boshlang'ich son sinovi: " + l.size());
                if (l.isEmpty()) { sender.send(chatId, "ℹ️ Sinovga mos tovar topilmadi.", stockBack()); return; }
                StringBuilder t = new StringBuilder("🧪 <b>Sinov: boshlang'ich son o'zgardi</b>\n");
                for (var d : l) t.append(batchLine(d));
                sender.send(chatId, t.append("\n\nAdesk → Товарные запасы da shu tovarlarning qoldig'ini tekshiring.").toString(),
                        inline(List.of(irow(btn("🗑 Qaytarish", "a:addb:sbo"), btn("⬅️ Orqaga", STOCK)))));
            });
            case "sba" -> {
                if (!batchesTried(chatId)) return;
                sender.edit(chatId, msgId, "🏁 <b>Boshlang'ich sonlarni to'g'rilash</b>\n\nFarq qilgan hamma tovarning " + cfg.start().format(DF) + " dagi soni MoySklad'dagiga tenglashadi. Keyin har to'liq sinxronda o'zi tekshiriladi. O'sha tovarlar sotilgan bo'lsa, oldingi oylar foydasi ham o'zgaradi.\n\nTo'g'rilansinmi?",
                        inline(List.of(irow(btn("✅ Ha, to'g'rilansin", "a:addb:sby"), btn("❌ Yo'q", STOCK)))));
            }
            case "sby" -> {
                if (!batchesTried(chatId)) return;
                job(chatId, "boshlang'ich sonlar", r -> {
                    var o = batches.apply(r);
                    if (!r.stopped() && o.left() == 0) cfg.setStockBatches(true);
                    audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "boshlang'ich sonlar: " + o.done() + ", xato " + o.failed());
                    sender.send(chatId, (o.left() > 0 ? "⚠️" : "✅") + " <b>Boshlang'ich sonlar</b>\n\n• To'g'rilandi: <b>" + o.done() + "</b> ta\n• Xato: <b>" + o.failed() + "</b> ta"
                            + (o.left() > 0 ? "\n• Qolgani: <b>" + o.left() + "</b> ta\n\nAvtomatik tuzatish yoqilmadi. Sababini 📒 Adesk → ⚠️ Xatolar'da ko'ring." : ""), stockBack());
                });
            }
            case "sbo" -> sender.edit(chatId, msgId, "🗑 <b>Boshlang'ich sonlarni qaytarish</b>\n\nBot o'zgartirgan <b>" + (batches.counts()[0] + batches.counts()[1]) + "</b> ta tovarning avvalgi soni qaytadi, avtomatik tuzatish ham o'chadi.\n\nQaytarilsinmi?",
                    inline(List.of(irow(btn("✅ Ha, qaytarilsin", "a:addb:sbx"), btn("❌ Yo'q", STOCK)))));
            case "sbx" -> job(chatId, "boshlang'ich sonlarni qaytarish", r -> {
                int[] c = batches.removeAll(r);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "boshlang'ich sonlar qaytdi: " + c[0] + ", xato " + c[1]);
                sender.send(chatId, (c[1] > 0 ? "⚠️" : "✅") + " Qaytarildi: <b>" + c[0] + "</b> ta tovar" + (c[1] > 0 ? " · xato: <b>" + c[1] + "</b> ta, qayta bosing" : ""), stockBack());
            });
            case "std" -> sender.edit(chatId, msgId, "🗑 <b>Ombor hujjatlarini Adesk'dan olib tashlash</b>\n\nBot yozgan <b>" + stock.counts()[0] + "</b> ta списание va <b>" + stock.counts()[1]
                    + "</b> ta оприходование o'chiriladi, avtomatik o'tkazish ham o'chadi. Boshqa yozuvlarga tegilmaydi.\n\nO'chirilsinmi?",
                    inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addb:stx"), btn("❌ Yo'q", STOCK)))));
            case "stx" -> job(chatId, "ombor hujjatlarini o'chirish", r -> {
                int[] c = stock.removeAll(r);
                audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "o'chirildi: " + c[0] + ", xato " + c[1]);
                sender.send(chatId, (c[1] > 0 ? "⚠️" : "✅") + " O'chirildi: <b>" + c[0] + "</b> ta yozuv" + (c[1] > 0 ? " · o'chmadi: <b>" + c[1] + "</b> ta, qayta bosing" : ""), stockBack());
            });
            case "sc" -> costScreen(chatId, msgId);
            case "scp" -> costPlan(chatId);
            case "sc1" -> costApply(u, true, chatId);
            case "sp1" -> payTrial(u, chatId);
            case "sca" -> {
                if (!tried(chatId)) return;
                sender.edit(chatId, msgId, "🧰 <b>Hammasini Adesk'ka yozish</b>\n\n" + cfg.start().format(DF) + " dan beri:\n• olingan xizmatlar o'z sanasida xarajatga yoziladi\n"
                        + "• kontragentlarga to'lovlar «hisob-kitob» statyasiga o'tadi, qarzi MoySklad'dagidek qoladi\n• xodimlar, o'z firmalarimiz va dividend to'lovidan «в обязательствах» belgisi olinadi: ular debitorda turmaydi\n• ularga «Закупка товаров» bilan berilgan pul «Прочие расходы»ga o'tadi, foyda shuncha kamayadi\n\n"
                        + "Keyingilari har sinxronda o'zi tuzatiladi. Oldingi oylar foydasi ham o'zgaradi.\n\nYozilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, yozilsin", "a:addb:scy"), btn("❌ Yo'q", COST)))));
            }
            case "scy" -> { if (tried(chatId)) costApply(u, false, chatId); }
            case "scd" -> sender.edit(chatId, msgId, "🗑 <b>Xizmat xarajatlarini Adesk'dan olib tashlash</b>\n\nBot yozgan <b>" + costs.counts()[0]
                    + "</b> ta xarajat o'chiriladi, <b>" + (pays.counts()[0] + pays.counts()[1]) + "</b> ta to'lov eski holatiga qaytadi, avtomatik yozish ham o'chadi. Boshqa yozuvlarga tegilmaydi.\n\nO'chirilsinmi?",
                    inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addb:scx"), btn("❌ Yo'q", COST)))));
            case "scx" -> job(chatId, "xizmat xarajatlarini o'chirish", r -> {
                var o = costs.removeAll(r);
                audit.log(u.getId(), "ADESK_XIZMAT", "settings", null, "o'chirildi: " + o.removed() + ", xato " + o.failed() + ", to'lov qaytdi " + o.paid() + ", xato " + o.payFailed());
                boolean bad = o.failed() + o.payFailed() > 0;
                sender.send(chatId, (bad ? "⚠️" : "✅") + " <b>Ortga qaytarildi</b>\n\n• Xarajat o'chirildi: <b>" + o.removed() + "</b> ta\n• To'lov eski holatiga qaytdi: <b>" + o.paid() + "</b> ta"
                        + (o.payLeft() > 0 ? "\n• Qo'lda o'zgartirilgani uchun tegilmadi: <b>" + o.payLeft() + "</b> ta" : "")
                        + (bad ? "\n• Xato: <b>" + (o.failed() + o.payFailed()) + "</b> ta, qayta bosing" : ""), costBack());
            });
            case "one" -> apply(u, true, chatId);
            case "all" -> {
                Long t = total();
                if (t == null) { sender.send(chatId, "❗️ Avval «🧮 Hisoblash» ni bosing."); return; }
                sender.edit(chatId, msgId, "💳 <b>Eski qarzlarni Adesk'ka yozish</b>\n\nJami: <b>" + sum(t) + "</b> so'm · sana "
                        + cfg.start().minusDays(1).format(DF) + "\nSinov yozuvi Adesk'da to'g'ri ko'ringan va Выручка o'zgarmagan bo'lsa davom eting.\n\n⚠️ Adesk balansi (Активы va Пассивы) hozir teng bo'lmasa, avval «⚖️ Balans farqi» ni hal qiling: bu yozuvlar farqni oshirishi mumkin.\n\nYozilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, yozilsin", "a:addb:ally"), btn("❌ Yo'q", BACK)))));
            }
            case "ally" -> apply(u, false, chatId);
            case "adj" -> {
                if (!cfg.debtCorrections() && !ready(chatId)) return;
                if (cfg.debtCorrections()) {
                    cfg.setDebtCorrections(false);
                    audit.log(u.getId(), "ADESK_QARZ", "settings", null, "korrektirovka=0");
                    screen(chatId, msgId);
                } else sender.edit(chatId, msgId, "📝 <b>Qarz korrektirovkalari</b>\n\n" + cfg.start().format(DF)
                        + " dan beri kiritilgan «Корректировка взаиморасчетов» hujjatlari Adesk'ka yoziladi. Keyin yangi, o'zgargan va o'chirilganlari "
                        + "har sinxronda o'zi yangilanadi. Xodimlar va o'z firmalarimizniki o'tmaydi.\n\nAdesk'dagi sanasi " + cfg.start().minusDays(1).format(DF)
                        + " bo'ladi: oylar balansi buzilmaydi. Yozilgach Adesk → Баланс → «Собрать заново» ni " + cfg.start().format(DF) + " dan bosing.\n\nYoqilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, yoqilsin", "a:addb:adjy"), btn("❌ Yo'q", BACK)))));
            }
            case "adjy" -> {
                if (!ready(chatId)) return;
                cfg.setDebtCorrections(true);
                audit.log(u.getId(), "ADESK_QARZ", "settings", null, "korrektirovka=1");
                sender.send(chatId, runner.requestRun(false, chatId) ? "⏳ Yoqildi, sinxron boshlandi. Natija shu yerga keladi."
                        : "✅ Yoqildi — keyingi sinxronda o'tadi.");
                screen(chatId, msgId);
            }
            case "del" -> {
                int[] c = debts.counts();
                sender.edit(chatId, msgId, "🗑 <b>Qarz yozuvlarini Adesk'dan olib tashlash</b>\n\nBoshlang'ich qarz: <b>" + c[0] + "</b> ta\nKorrektirovka: <b>"
                        + c[1] + "</b> ta\nBoshqa yozuvlarga tegilmaydi, korrektirovkalarni o'tkazish ham o'chadi.\n\nO'chirilsinmi?",
                        inline(List.of(irow(btn("✅ Ha, o'chirilsin", "a:addb:dely"), btn("❌ Yo'q", BACK)))));
            }
            case "dely" -> job(chatId, "qarz yozuvlarini o'chirish", r -> {
                Outcome o = debts.removeAll(r);
                audit.log(u.getId(), "ADESK_QARZ", "settings", null, "o'chirildi: " + o.removed() + ", xato " + o.failed());
                sender.send(chatId, (o.failed() > 0 ? "⚠️" : "✅") + " O'chirildi: <b>" + o.removed() + "</b> ta"
                        + (o.failed() > 0 ? " · o'chmadi: <b>" + o.failed() + "</b> ta, qayta bosing" : ""), back());
            });
            default -> screen(chatId, msgId);
        }
    }

    /** MoySklad «Начальный остаток» jami kiritildi: hisoblab solishtiriladi, teng bo'lsa yozishga ruxsat beriladi. */
    public void onTotal(AppUser u, String text, long chatId) {
        if (text.equals("-")) { sender.send(chatId, "❌ Bekor qilindi."); screen(chatId, 0); return; }
        long expected;
        try { expected = AdeskOpeningService.parseSum(text.replace('−', '-').replace('\u00a0', ' ').replace('\u202f', ' ')); }
        catch (IllegalArgumentException e) { sender.send(chatId, "⚠️ " + esc(e.getMessage()), back()); return; }
        job(chatId, "eski qarzlarni hisoblash", r -> {
            Openings o = debts.compute();
            boolean ok = o.matches(expected);
            cfg.set(AdeskConfig.DEBT_TOTAL, ok ? String.valueOf(o.total()) : "");
            audit.log(u.getId(), "ADESK_QARZ", "settings", null, "hisob " + o.total() + ", MoySklad " + expected);
            List<Object[]> rows = new ArrayList<>();
            for (Opening x : o.rows()) rows.add(new Object[]{x.name(), x.tiyin() < 0 ? "bizga qarzdor" : "biz qarzdormiz", x.tiyin() / 100.0, x.cpId()});
            sender.sendDocument(chatId, excel.buildSheets(List.of(new SheetDef("Eski qarzlar", new String[]{"Kontragent", "Ma'nosi", "Qoldiq", "MoySklad ID"}, rows))),
                    "eski-qarzlar-" + cfg.start() + ".xlsx", "💳 " + cfg.start().format(DF) + " boshidagi qarzlar");
            String t = "💳 <b>Eski qarzlar hisoblandi</b>\n\n• Kontragentlar: <b>" + rows.size() + "</b> ta\n• Bizga qarz: <b>" + sum(o.owedToUs())
                    + "</b> so'm\n• Biz qarz: <b>" + sum(o.owedByUs()) + "</b> so'm\n• Jami: <b>" + sum(o.total()) + "</b> so'm\n• MoySklad: <b>" + sum(expected) + "</b> so'm\n" + RULE + "\n";
            if (ok) sender.send(chatId, t + "✅ Teng. Endi bitta yozuv bilan sinang:",
                    inline(List.of(irow(btn("🧪 1 ta yozuv", "a:addb:one")), irow(btn("⬅️ Orqaga", BACK)))));
            else sender.send(chatId, t + "⚠️ Farq: <b>" + sum(o.total() - expected) + "</b> so'm — hech narsa yozilmaydi. "
                    + "Hisobot sanasi " + cfg.start().format(DF) + " dan boshlanganini tekshiring. MoySklad arxivdagi kontragent qarzini hisobotda ko'rsatmaydi: ularning qarzini jamiga qo'shib yuboring. Vaqti hali kelmagan hujjat bo'lsa, keyinroq qayta hisoblang.", back());
        });
    }

    /** Korrektirovkalar 212 ta yozuvni birdan beradi: avval jami teng chiqishi (ishora va ro'yxat to'g'ri) va sinov yozuvi kerak. */
    private boolean ready(long chatId) {
        if (total() != null && debts.counts()[0] > 0) return true;
        sender.send(chatId, "❗️ Avval «🧮 Hisoblash» va «🧪 1 ta yozuv» ni bajaring.");
        return false;
    }

    private void apply(AppUser u, boolean one, long chatId) {
        Long t = total();
        if (t == null) { sender.send(chatId, "❗️ Avval «🧮 Hisoblash» ni bosing."); return; }
        job(chatId, "eski qarzlarni yozish", r -> {
            Outcome o = debts.applyOpenings(r, t, one);
            audit.log(u.getId(), "ADESK_QARZ", "settings", null, (one ? "sinov: " : "hammasi: ") + o.created() + " yangi, " + o.updated() + " yangilandi, " + o.failed() + " xato");
            if (one) {
                if (o.sample().isEmpty()) sender.send(chatId, o.failed() > 0 ? "⚠️ Sinov yozuvi o'tmadi — sababi 📒 Adesk → ⚠️ Xatolar'da." : "ℹ️ Yozilmagan qarz qolmagan.", back());
                else sender.send(chatId, "🧪 <b>Sinov yozuvi Adesk'ka yozildi</b>\n\n" + esc(o.sample()) + " so'm · " + cfg.start().minusDays(1).format(DF)
                        + "\n\nAdesk'da tekshiring:\n• kontragent qarzi to'g'ri tomonga o'zgarganmi\n• ОПиУ, " + cfg.start().minusDays(1).format(DateTimeFormatter.ofPattern("MM.yyyy")) + " oyi: Выручка va foyda o'zgarmaganmi\n• Баланс: qarz qo'shilib, qarshi tomoni qayerga yozilgan\n\nTo'g'ri bo'lsa, qolganini yozing:",
                        inline(List.of(irow(btn("✅ Qolganini yozish", "a:addb:all")), irow(btn("🗑 O'chirish", "a:addb:del"), btn("⬅️ Orqaga", BACK)))));
                return;
            }
            sender.send(chatId, (o.failed() > 0 || o.left() > 0 ? "⚠️" : "✅") + " <b>Eski qarzlar yozildi</b>\n\n• Yangi: <b>" + o.created() + "</b> ta\n• Yangilandi: <b>" + o.updated()
                    + "</b> ta\n• Olib tashlandi: <b>" + o.removed() + "</b> ta\n• Xato: <b>" + o.failed() + "</b> ta"
                    + (o.left() > 0 ? "\n\nYozilmagani: <b>" + o.left() + "</b> ta — tugmani qayta bosing, yozilganlari takrorlanmaydi." : ""), back());
        });
    }

    /** ⚖️ Adesk «баланс расходится» sabablari oyma-oy: faqat o'qiydi, xabar + Excel. */
    private void balanceReport(AppUser u, long chatId) {
        job(chatId, "balans farqini hisoblash", r -> {
            AdeskBalanceService.Result b = balance.compute();
            audit.log(u.getId(), "ADESK_BALANS", "settings", null, "to'lov " + b.payments() + ", xizmat " + b.services());
            DateTimeFormatter my = DateTimeFormatter.ofPattern("MM.yyyy");
            List<Object[]> months = new ArrayList<>(), payees = new ArrayList<>(), items = new ArrayList<>();
            StringBuilder t = new StringBuilder("⚖️ <b>Adesk balansi nega teng emas</b>\n\n");
            for (var m : b.months()) {
                months.add(new Object[]{m.month().format(my), m.payments() / 100.0, m.services() / 100.0, m.other() / 100.0, m.net() / 100.0});
                t.append("• ").append(m.month().format(my)).append(": <b>").append(sum(m.net())).append("</b> so'm\n");
            }
            for (var p : b.payees()) payees.add(new Object[]{p.name(), p.payments() / 100.0, p.services() / 100.0, p.net() / 100.0, p.purchases() / 100.0, kind(p), String.valueOf(p.id())});
            for (var i : b.items()) items.add(new Object[]{i.date().format(DF), i.payment() ? "To'lov" : "Xizmat", i.contractor(), i.category(), i.tiyin() / 100.0,
                    i.accrual() == null ? "" : i.accrual().format(DF), i.text(), String.valueOf(i.adeskId())});
            sender.sendDocument(chatId, excel.buildSheets(List.of(
                    new SheetDef("Oylar", new String[]{"Oy", "Xarajat to'lovlari (+)", "Xizmat priyomkalari (−)", "Kredit va aktiv to'lovlari (−)", "Balansga ta'siri"}, months),
                    new SheetDef("Kontragentlar", new String[]{"Kontragent", "Xarajat to'lovlari (+)", "Xizmat priyomkalari (−)", "Balansga ta'siri", "Закупка statyasida to'langan", "Turi", "Adesk ID"}, payees),
                    new SheetDef("Yozuvlar", new String[]{"Sana", "Turi", "Kontragent", "Statya", "Balansga ta'siri", "Начисление sanasi", "Izoh", "Adesk ID"}, items))),
                    "balans-farqi-" + cfg.today() + ".xlsx", "⚖️ Balans farqi, kontragentlar va yozuvlar bo'yicha");
            var hidden = b.hiddenExpense();
            var dbl = b.maybeDouble();
            var shift = b.shiftedAccrual();
            t.append(RULE).append("\n<b>Sabablari</b>\n• Xarajat to'lovi «bizga qarz» bo'lib qolgan: <b>").append(sum(b.payments()))
                    .append("</b> so'm\n• Xizmat priyomkasi foydaga xarajat bo'lmagan: <b>").append(sum(b.services())).append("</b> so'm\n");
            if (b.other() != 0) t.append("• Kredit va aktiv to'lovi hech qayerga tushmagan: <b>").append(sum(b.other())).append("</b> so'm\n");
            if (b.paidWithoutService() != 0) t.append("\nXizmati kiritilmaganlarga to'langan: <b>").append(sum(b.paidWithoutService())).append("</b> so'm");
            if (!hidden.isEmpty()) t.append("\nXizmat haqi «Закупка» statyasida: <b>").append(hidden.size()).append("</b> ta kontragent");
            if (!dbl.isEmpty()) t.append("\nXarajati ikki marta yozilgan bo'lishi mumkin: <b>").append(dbl.size()).append("</b> ta kontragent");
            if (!shift.isEmpty()) t.append("\nНачисление oyi boshqa: <b>").append(shift.size()).append("</b> ta to'lov");
            if (b.unknownFlag() > 0) t.append("\n⚠️ Adesk «в обязательствах» belgisini bermadi: <b>").append(b.unknownFlag()).append("</b> ta to'lov");
            if (b.unread() > 0) t.append("\n⚠️ Kontragenti topilmadi: <b>").append(b.unread()).append("</b> ta priyomka");
            if (!b.forcedCats().isEmpty()) t.append("\nKontragentsiz bo'lmaydigan statyalar: ").append(esc(String.join(", ", b.forcedCats())));
            t.append("\n\nAdesk → Баланс dagi farqning oylik o'sishi bilan solishtiring: qancha yaqin bo'lsa, sabablar shuncha to'liq. Hech narsa o'zgartirilmadi.");
            sender.send(chatId, t.toString(), back());
        });
    }

    /* ---------- 🟰 Tenglik ---------- */

    private void levelScreen(long chatId, int msgId) {
        int[] c = level.counts();
        String s = "🟰 <b>Tenglik</b>\n\nYangi hujjatlar Adesk'da Активы va Пассивы tengligini buzmasligi uchun farqni bot o'zi yopadi.\n" + RULE
                + "\nHolat: " + onOff(cfg.level()) + "\nTiyinlar farqi: " + onOff(cfg.levelRound()) + "\nHisob boshlanishi: <b>" + cfg.levelFrom().format(DF) + "</b>\nAdesk'da yozuvlar: <b>" + c[0] + "</b> ta"
                + (c[1] > 0 ? "\n⚠️ Xato: <b>" + c[1] + "</b> ta" : "") + "\n\nAmalni tanlang:";
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("🧮 Hisoblash", "a:addb:lvp"), btn("🧪 Sinov", "a:addb:lv1")));
        if (level.trialState() == 1) kb.add(irow(btn("🗑 Sinovni o'chirish", "a:addb:lvd")));
        kb.add(irow(cfg.level() ? btn("⚪ O'chirish", "a:addb:lvx") : btn("🟢 Yoqish", "a:addb:lva")));
        if (cfg.level()) kb.add(irow(btn("🔢 Tiyinlar: " + (cfg.levelRound() ? "o'chirish" : "yoqish"), "a:addb:lvr")));
        kb.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, s, inline(kb)); else sender.send(chatId, s, inline(kb));
    }

    private boolean levelTried(long chatId) {
        int t = level.trialState();
        if (t == 2) return true;
        sender.send(chatId, t == 1 ? "❗️ Avval balansni tekshirib, sinovni o'chiring." : "❗️ Avval «🧪 Sinov» ni bajaring.", t == 1 ? levelTrialKb() : levelBack());
        return false;
    }

    private void levelPlan(long chatId) {
        job(chatId, "tenglikni hisoblash", r -> {
            var p = level.plan();
            StringBuilder t = new StringBuilder("🟰 <b>Tenglik hisobi</b>\n\nYaxlitlash farqi oylar bo'yicha:\n").append(RULE);
            p.rounding().forEach((m, v) -> t.append("\n• ").append(m.format(DateTimeFormatter.ofPattern("MM.yyyy"))).append(": <b>").append(sum(v)).append("</b> so'm"));
            t.append("\n\nTa'minotchiga boshqa narxda qaytarilgan: <b>").append(p.returns().size()).append("</b> ta");
            for (var g : p.returns().subList(0, Math.min(10, p.returns().size()))) t.append("\n• №").append(esc(g.number())).append(" · ").append(g.date().format(DF)).append(" · ")
                    .append(g.diff() == null ? "olingan narxi topilmadi" : "<b>" + sum(g.diff()) + "</b> so'm");
            if (!p.kinds()) t.append("\n\n⚠️ Adesk statya turini bermadi: foydaga tushmaydigan to'lovlar faqat statya nomidan aniqlanadi.");
            sender.send(chatId, t.append("\n\n").append(cfg.levelFrom().format(DF)).append(" gacha bo'lgani Adesk'da qo'lda yozilgan, bot uni yozmaydi.\nHech narsa o'zgartirilmadi.").toString(), levelBack());
        });
    }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup levelBack() { return inline(List.of(irow(btn("⬅️ Orqaga", LEVEL)))); }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup levelTrialKb() {
        return inline(List.of(irow(btn("🗑 Sinovni o'chirish", "a:addb:lvd")), irow(btn("⬅️ Orqaga", LEVEL))));
    }

    /* ---------- 📦 Ombor hujjatlari ---------- */

    private void stockScreen(long chatId, int msgId) {
        int[] c = stock.counts();
        String s = "📦 <b>Ombor hujjatlari</b>\n\nMoySklad'dagi списание va оприходование Adesk'ka o'tkaziladi, ombor ikkalasida bir xil o'zgaradi.\n" + RULE
                + "\nHolat: " + (cfg.stockDocs() ? "🟢 yoqiq" : "⚪ o'chiq") + "\nAdesk'da списание: <b>" + c[0] + "</b> ta\nAdesk'da оприходование: <b>" + c[1] + "</b> ta\nMinuslarni tuzatish: " + onOff(cfg.stockMinus())
                + "\nQaytgan tovar: " + onOff(cfg.stockReturns()) + "\nBoshlang'ich sonlar: " + onOff(cfg.stockBatches())
                + (c[2] > 0 ? "\n⚠️ Xato: <b>" + c[2] + "</b> ta" : "") + "\n\nAmalni tanlang:";
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("🧮 Hisoblash", "a:addb:stp"), btn("🧪 Sinov", "a:addb:st1")));
        kb.add(irow(btn("✅ Hammasi", "a:addb:sta"), btn("➖ Minuslar", "a:addb:stm")));
        kb.add(irow(btn("↩️ Qaytgan tovar", "a:addb:srm"), btn("🏁 Bosh son", "a:addb:sbm")));
        if (c[0] + c[1] + c[2] > 0) kb.add(irow(btn("🗑 Adesk'dan o'chirish", "a:addb:std")));
        kb.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, s, inline(kb)); else sender.send(chatId, s, inline(kb));
    }

    private void stockPlan(long chatId) {
        job(chatId, "ombor hujjatlarini hisoblash", r -> {
            var p = stock.plan();
            StringBuilder t = new StringBuilder("📦 <b>MoySklad ombor hujjatlari</b>\n");
            p.months().forEach((m, v) -> t.append("\n• ").append(m.format(DateTimeFormatter.ofPattern("MM.yyyy"))).append(": списание <b>").append(sum(v[0]))
                    .append("</b> · оприходование <b>").append(sum(v[1])).append("</b> so'm"));
            sender.send(chatId, t.append("\n").append(RULE).append("\nСписание: <b>").append(p.losses()).append("</b> ta · оприходование: <b>").append(p.enters())
                    .append("</b> ta\nAdesk'da yozilgani: <b>").append(p.written()).append("</b> ta\n\nHech narsa o'zgartirilmadi.").toString(), stockBack());
        });
    }

    private static String onOff(boolean on) { return on ? "🟢 yoqiq" : "⚪ o'chiq"; }

    private boolean returnsTried(long chatId) {
        if (!cfg.stockDocs()) { sender.send(chatId, "❗️ Avval «✅ Hammasi» ni bajaring.", stockBack()); return false; }
        if (stock.returnsCount() > 0) return true;
        sender.send(chatId, "❗️ Avval «🧪 Sinov» ni bajaring.", stockBack());
        return false;
    }

    private boolean batchesTried(long chatId) {
        if (batches.counts()[0] > 0) return true;
        sender.send(chatId, "❗️ Avval «🧪 Sinov» ni bajaring.", stockBack());
        return false;
    }

    private void returnPlan(long chatId) {
        job(chatId, "qaytgan tovarni hisoblash", r -> {
            var p = stock.returnPlan(r);
            StringBuilder t = new StringBuilder("↩️ <b>Qaytgan tovar</b>\n\nXaridor qaytargan tovar MoySklad omboriga tushadi, Adesk omboriga tushmaydi. Shu oyda qayta sotilgani hisobga olinmaydi, faqat oy oxirida omborda qolgani yoziladi.\n").append(RULE);
            p.months().forEach((m, v) -> t.append("\n• ").append(m.format(DateTimeFormatter.ofPattern("MM.yyyy"))).append(": <b>").append(sum(v)).append("</b> so'm"));
            t.append("\n\nJami: <b>").append(p.docs()).append("</b> ta qaytarish · tannarxi <b>").append(sum(p.tiyin())).append("</b> so'm\n");
            for (var i : p.items()) t.append("\n• ").append(esc(i.name())).append(" · ").append(i.qty()).append(" dona · <b>").append(sum(i.tiyin())).append("</b> so'm");
            if (p.skipped() > 0) t.append("\n\n⚠️ Hisobi MoySklad qoldig'iga to'g'ri kelmagan, tegilmaydi: <b>").append(p.skipped()).append("</b> ta tovar");
            if (p.noCost() > 0) t.append("\n⚠️ Tannarxi topilmadi, o'tmaydi: <b>").append(p.noCost()).append("</b> ta qator");
            t.append("\n\nHolat: ").append(onOff(cfg.stockReturns())).append("\nHech narsa o'zgartirilmadi.");
            List<List<InlineKeyboardButton>> kb = new ArrayList<>();
            if (!cfg.stockReturns()) kb.add(irow(btn("🧪 Sinov", "a:addb:sr1"), btn("✅ Hammasi", "a:addb:sra")));
            if (stock.returnsCount() > 0) kb.add(irow(btn("🗑 O'chirish", "a:addb:sro")));
            kb.add(irow(btn("⬅️ Orqaga", STOCK)));
            sender.send(chatId, t.toString(), inline(kb));
        });
    }

    private void batchPlan(long chatId) {
        job(chatId, "boshlang'ich sonlarni solishtirish", r -> {
            var s = batches.scan(r);
            StringBuilder t = new StringBuilder("🏁 <b>Boshlang'ich sonlar</b>\n\n" + cfg.start().format(DF) + " dagi tovar soni Adesk'da MoySklad'dagidan farq qiladiganlar.\n").append(RULE)
                    .append("\nFarqli: <b>").append(s.diffs().size()).append("</b> ta tovar\nQo'shiladi: <b>").append(sum(s.up())).append("</b> so'm\nKamayadi: <b>").append(sum(s.down())).append("</b> so'm\n");
            for (var d : s.diffs().subList(0, Math.min(15, s.diffs().size()))) t.append(batchLine(d));
            if (s.skipped() > 0) t.append("\n\nMoySklad'da arxivda, tegilmaydi: <b>").append(s.skipped()).append("</b> ta");
            t.append("\n\nHolat: ").append(onOff(cfg.stockBatches())).append("\nHech narsa o'zgartirilmadi.");
            List<List<InlineKeyboardButton>> kb = new ArrayList<>();
            if (!s.diffs().isEmpty()) kb.add(irow(btn("🧪 Sinov", "a:addb:sb1"), btn("✅ Hammasi", "a:addb:sba")));
            if (batches.counts()[0] + batches.counts()[1] > 0) kb.add(irow(btn("🗑 Qaytarish", "a:addb:sbo")));
            kb.add(irow(btn("⬅️ Orqaga", STOCK)));
            sender.send(chatId, t.toString(), inline(kb));
        });
    }

    private static String batchLine(uz.kassa.service.adesk.AdeskBatchService.Diff d) {
        return "\n• " + esc(d.name()) + ": Adesk'da <b>" + num(d.have()) + "</b>, MoySklad'da <b>" + num(d.want()) + "</b> · " + sum(d.delta()) + " so'm";
    }

    private static String num(double q) { return java.math.BigDecimal.valueOf(q).stripTrailingZeros().toPlainString(); }

    private void minusPlan(long chatId) {
        job(chatId, "minuslarni hisoblash", r -> {
            var p = stock.minusPlan(r);
            boolean on = cfg.stockMinus();
            StringBuilder t = new StringBuilder("➖ <b>Minusni yopgan kirimlar</b>\n\nMoySklad'da qoldiq minusda bo'lsa, yangi kirim avval minusni yopadi. Adesk esa kirimni to'liq qo'shadi va tovar ortiqcha ko'rinadi.\n")
                    .append(RULE).append("\nОприходование: <b>").append(p.enters()).append("</b> ta · <b>").append(sum(p.enterTiyin())).append("</b> so'm\n");
            if (p.supplies() > 0) t.append("Приёмка: <b>").append(p.supplies()).append("</b> ta · <b>").append(sum(p.supplyTiyin())).append("</b> so'm\n");
            t.append("Tovarlar: <b>").append(p.products()).append("</b> ta\n");
            for (var i : p.items()) t.append("\n• ").append(esc(i.name())).append(" · ").append(i.qty()).append(" dona · <b>").append(sum(i.tiyin())).append("</b> so'm");
            if (!p.free().isEmpty()) {
                t.append("\n\n<b>Narxi 0 otgruzkalar: ").append(p.free().size()).append(" ta</b>\nSummasi nol bo'lgani uchun Adesk'ka o'tmagan, tovari omborda ortiqcha turibdi.");
                for (var f : p.free().subList(0, Math.min(15, p.free().size())))
                    t.append("\n• №").append(esc(f.number())).append(" · ").append(f.date().format(DF)).append(" · ").append(esc(f.goods().length() > 90 ? f.goods().substring(0, 89) + "…" : f.goods()));
            }
            if (!p.skipped().isEmpty()) {
                t.append("\n\n⚠️ Hisobi MoySklad qoldig'iga to'g'ri kelmagan, tegilmaydi: <b>").append(p.skipped().size()).append("</b> ta tovar");
                for (String n : p.skipped().subList(0, Math.min(10, p.skipped().size()))) t.append("\n• ").append(esc(n));
            }
            if (on) {
                sender.send(chatId, t.append("\n\n🟢 Tuzatish yoqiq, har to'liq sinxronda o'zi yangilanadi.").toString(),
                        inline(List.of(irow(btn("⚪ O'chirish", "a:addb:stmo")), irow(btn("⬅️ Orqaga", STOCK)))));
                return;
            }
            if (p.products() == 0 && p.free().isEmpty()) { sender.send(chatId, t.append("\n\n✅ Tuzatadigan minus yo'q.").toString(), stockBack()); return; }
            t.append("\n\nTuzatilsa:\n• оприходование'dagi shu donalar Adesk omboriga qo'shilmaydi, foyda o'zgarmaydi\n");
            if (p.supplies() > 0) t.append("• приёмка'dagisi tannarxga yoziladi, foyda shu summaga kamayadi\n");
            if (!p.free().isEmpty()) t.append("• narxi 0 otgruzkadagi tovar tannarxga yoziladi, foyda shu tannarxga kamayadi\n");
            t.append("• Adesk → Баланс farqi vaqtincha o'zgaradi: keyin «Собрать заново» bir marta bosiladi\n\nTuzatilsinmi?");
            sender.send(chatId, t.toString(), inline(List.of(irow(btn("✅ Ha, tuzatilsin", "a:addb:stmy"), btn("❌ Yo'q", STOCK)))));
        });
    }

    private void stockTrial(AppUser u, long chatId) {
        job(chatId, "ombor sinovi", r -> {
            var l = stock.trial(r);
            audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "sinov: " + l.size());
            if (l.isEmpty()) { sender.send(chatId, "ℹ️ Sinovga mos hujjat topilmadi.", stockBack()); return; }
            StringBuilder t = new StringBuilder("🧪 <b>Sinov hujjatlari Adesk'ka yozildi</b>\n");
            for (var x : l) t.append("\n• ").append(x.loss() ? "Списание" : "Оприходование").append(" №").append(esc(x.number())).append(" · ").append(x.date().format(DF)).append(" · <b>").append(sum(x.tiyin()))
                    .append("</b> so'm\n").append(x.loss() ? "Запасы va foyda shu tovar tannarxiga kamayishi kerak\n" : "Запасы shu summaga oshishi, foyda va qarzlar o'zgarmasligi kerak\n");
            sender.send(chatId, t.append("\nAdesk → Баланс da shu oylarni tekshiring: Активы va Пассивы farqi o'zgarmasligi kerak.").toString(),
                    inline(List.of(irow(btn("🗑 O'chirish", "a:addb:std"), btn("⬅️ Orqaga", STOCK)))));
        });
    }

    /** Ommaviy yozish ikkala tur sinalgandan keyin. */
    private boolean stockTried(long chatId) {
        int[] c = stock.counts();
        if (c[0] > 0 && c[1] > 0) return true;
        sender.send(chatId, "❗️ Avval «🧪 Sinov» ni bajaring.", stockBack());
        return false;
    }

    private void stockApply(AppUser u, long chatId) {
        job(chatId, "ombor hujjatlarini yozish", r -> {
            var o = stock.apply(r);
            boolean stopped = r.stopped();
            if (!stopped) cfg.setStockDocs(true);
            audit.log(u.getId(), "ADESK_OMBOR", "settings", null, "hammasi: " + o.created() + " yangi, " + o.updated() + " yangilandi, " + o.failed() + " xato");
            sender.send(chatId, (stopped || o.failed() + o.left() > 0 ? "⚠️" : "✅") + (stopped ? " <b>To'xtatildi, avtomatik o'tkazish yoqilmadi</b>" : " <b>Ombor hujjatlari yozildi</b>")
                    + "\n\n• Yangi yozuv: <b>" + o.created() + "</b> ta\n• Yangilandi: <b>" + o.updated() + "</b> ta\n• Olib tashlandi: <b>" + o.removed() + "</b> ta\n• Xato: <b>" + o.failed() + "</b> ta"
                    + (o.left() > 0 ? "\n\nQolgani: <b>" + o.left() + "</b> ta. Sababini 📒 Adesk → ⚠️ Xatolar'da ko'ring, keyin qayta bosing." : "")
                    + "\n\nHar оприходование Adesk'da ikki yozuv bo'ladi: tovar kirimi va uning qarzini yopish.", stockBack());
        });
    }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup stockBack() { return inline(List.of(irow(btn("⬅️ Orqaga", STOCK)))); }

    /* ---------- 👤 To'lov egalari ---------- */

    private void agentScreen(long chatId, int msgId) {
        var l = sync.agentDiffs();
        boolean on = cfg.payAgents();
        String s = "👤 <b>To'lov egalari</b>\n\nMoySklad'da to'lovning kontragenti keyin almashtirilsa, Adesk'da eskisi qolib ketadi va qarzlar farq qiladi.\n" + RULE
                + "\nAvtomatik almashtirish: " + (on ? "🟢 yoqiq" : "⚪ o'chiq") + "\nFarq qiladigan to'lovlar: " + (l == null ? "hali tekshirilmagan" : "<b>" + l.size() + "</b> ta") + "\n\nAmalni tanlang:";
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("🔄 Tekshirish", "a:addb:par"), btn("📋 Ro'yxat", "a:addb:pal")));
        kb.add(irow(on ? btn("⚪ O'chirish", "a:addb:pax") : btn("✅ Almashtirish", "a:addb:pay")));
        kb.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, s, inline(kb)); else sender.send(chatId, s, inline(kb));
    }

    private void agentList(long chatId) {
        var l = sync.agentDiffs();
        if (l == null) { sender.send(chatId, "❗️ Avval «🔄 Tekshirish» ni bosing.", agentBack()); return; }
        if (l.isEmpty()) { sender.send(chatId, "✅ Hamma to'lovning egasi MoySklad bilan bir xil.", agentBack()); return; }
        List<Object[]> rows = new ArrayList<>();
        for (var x : l) rows.add(new Object[]{x.date().format(DF), x.number(), x.income() ? "Kirim" : "Chiqim", x.tiyin() / 100.0, x.was(), x.now(), String.valueOf(x.adeskId())});
        sender.sendDocument(chatId, excel.buildSheets(List.of(new SheetDef("To'lov egalari",
                new String[]{"Sana", "MoySklad №", "Turi", "Summa", "Adesk'da hozir", "MoySklad'da", "Adesk ID"}, rows))), "tolov-egalari-" + cfg.today() + ".xlsx",
                "👤 Egasi farq qiladigan to'lovlar: " + l.size() + " ta");
    }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup agentBack() { return inline(List.of(irow(btn("⬅️ Orqaga", "a:addb:pa")))); }

    /* ---------- 🧰 Xizmat xarajatlari ---------- */

    private void costScreen(long chatId, int msgId) {
        int[] c = costs.counts(), p = pays.counts();
        String s = "🧰 <b>Xizmat xarajatlari</b>\n\nOlingan xizmat (ish haqi, yetkazib berish, ta'mirlash) Adesk'da faqat qarz bo'lib yoziladi. "
                + "Bu bo'lim uni o'sha kuni xarajatga ham yozadi va to'lovlarni tuzatadi: ular ikkinchi marta xarajat bo'lmaydi va ortiqcha qarz qoldirmaydi.\n" + RULE + "\nHolat: " + (cfg.serviceCosts() ? "🟢 yoqiq" : "⚪ o'chiq")
                + "\nXarajat yozilgan: <b>" + c[0] + "</b> ta\nTo'lov tuzatilgan: <b>" + (p[0] + p[1]) + "</b> ta"
                + (c[1] + p[2] > 0 ? "\n⚠️ Xato: <b>" + (c[1] + p[2]) + "</b> ta" : "") + "\n\nAmalni tanlang:";
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("🧮 Hisoblash", "a:addb:scp")));
        kb.add(irow(btn("🧪 Xizmat sinovi", "a:addb:sc1"), btn("🧪 To'lov sinovi", "a:addb:sp1")));
        kb.add(irow(btn("✅ Hammasi", "a:addb:sca")));
        if (c[0] + p[0] + p[1] + p[2] > 0) kb.add(irow(btn("🗑 Adesk'dan o'chirish", "a:addb:scd")));
        kb.add(irow(btn("⬅️ Orqaga", BACK)));
        if (msgId > 0) sender.edit(chatId, msgId, s, inline(kb)); else sender.send(chatId, s, inline(kb));
    }

    private void costPlan(long chatId) {
        job(chatId, "xizmat xarajatlarini hisoblash", r -> {
            var p = costs.plan();
            StringBuilder t = new StringBuilder("🧰 <b>Olingan xizmatlar</b>\n\n");
            p.months().forEach((m, v) -> t.append("• ").append(m.format(DateTimeFormatter.ofPattern("MM.yyyy"))).append(": <b>").append(sum(v)).append("</b> so'm\n"));
            t.append(RULE).append("\nJami: <b>").append(sum(p.total())).append("</b> so'm · <b>").append(p.count()).append("</b> ta priyomka\nAdesk'da yozilgani: <b>")
                    .append(p.written()).append("</b> ta\n\n<b>To'lovlar</b>");
            var s = p.pays();
            t.append("\n• Belgisi olinadi: <b>").append(s.count(AdeskPayFixService.Group.NONE)).append("</b> ta · <b>").append(sum(s.sum(AdeskPayFixService.Group.NONE)))
                    .append("</b> so'm\n   shundan «Закупка»dan «Прочие расходы»ga: <b>").append(s.purchases()[0]).append("</b> ta · <b>").append(sum(s.purchases()[1]))
                    .append("</b> so'm\n• «Hisob-kitob»ga o'tadi: <b>").append(s.count(AdeskPayFixService.Group.SERVICE)).append("</b> ta · <b>").append(sum(s.sum(AdeskPayFixService.Group.SERVICE)))
                    .append("</b> so'm\n   shundan MoySklad'da priyomkasi yo'q: <b>").append(sum(AdeskPayFixService.Scan.sum(p.noReceipt())))
                    .append("</b> so'm\n• Boshqa sabab bilan tegilmaydi: <b>").append(s.skipped().size()).append("</b> ta · <b>").append(sum(AdeskPayFixService.Scan.sum(s.skipped()))).append("</b> so'm");
            long rest = AdeskPayFixService.Scan.sum(s.skipped());
            if (rest != 0) t.append("\n\n⚠️ Tegilmaydigan <b>").append(sum(rest)).append("</b> so'm yozilgandan keyin ham balans farqi bo'lib qoladi.");
            Set<String> forced = pays.forced(s);
            if (!forced.isEmpty()) t.append("\n⚠️ Adesk belgisini olishga ruxsat bermasligi mumkin: ").append(esc(String.join(", ", forced))).append(". Sinov shulardan olinadi.");
            t.append("\n\nHech narsa o'zgartirilmadi.");
            List<Object[]> rows = new ArrayList<>();
            for (var x : p.noReceipt()) rows.add(payRow(x));
            for (var x : s.skipped()) rows.add(payRow(x));
            for (var x : s.shifted()) rows.add(payRow(x));
            if (!rows.isEmpty()) sender.sendDocument(chatId, excel.buildSheets(List.of(new SheetDef("E'tibor kerak",
                    new String[]{"Sana", "Kontragent", "Statya", "Summa", "Sababi", "Izoh", "Adesk ID"}, rows))), "tolovlar-" + cfg.today() + ".xlsx", "🧰 Priyomkasi yo'q va bot tegmaydigan to'lovlar");
            sender.send(chatId, t.toString(), costBack());
        });
    }

    private static Object[] payRow(AdeskPayFixService.Left x) {
        return new Object[]{x.tx().date().format(DF), x.tx().contractorName(), x.tx().categoryName(), -x.tx().signedTiyin() / 100.0, x.why(), x.tx().description(), String.valueOf(x.tx().id())};
    }

    /** Ommaviy yozish faqat uchala sinovdan keyin: xizmat, belgisi olingan to'lov, «hisob-kitob» to'lovi. */
    private boolean tried(long chatId) {
        int[] p = pays.counts();
        if (costs.counts()[0] > 0 && p[0] > 0 && p[1] > 0) return true;
        sender.send(chatId, "❗️ Avval «🧪 Xizmat sinovi» va «🧪 To'lov sinovi» ni bajaring.", costBack());
        return false;
    }

    private void payTrial(AppUser u, long chatId) {
        job(chatId, "to'lov sinovi", r -> {
            var l = costs.payTrial(r);
            audit.log(u.getId(), "ADESK_XIZMAT", "settings", null, "to'lov sinovi: " + l.size());
            if (l.isEmpty()) { sender.send(chatId, "ℹ️ Sinovga mos to'lov topilmadi.", costBack()); return; }
            StringBuilder t = new StringBuilder("🧪 <b>Sinov to'lovlari tuzatildi</b>\n");
            for (var x : l) {
                boolean none = x.group() == AdeskPayFixService.Group.NONE;
                t.append("\n• №").append(esc(x.number())).append(" · ").append(x.date().format(DF)).append(" · ").append(esc(String.valueOf(x.contractor()))).append(" · <b>").append(sum(x.tiyin()))
                        .append("</b> so'm\n").append(none ? "Belgisi olindi: " : "«Hisob-kitob»ga o'tdi: ").append(x.date().format(DateTimeFormatter.ofPattern("MM.yyyy")))
                        .append(none ? " oyida Активы shu summaga kamayishi kerak\n" : " oyida Пассивы shu summaga oshishi kerak\n");
            }
            sender.send(chatId, t.append("\nAdesk → Баланс da tekshiring.").toString(), inline(List.of(irow(btn("🗑 Ortga qaytarish", "a:addb:scd"), btn("⬅️ Orqaga", COST)))));
        });
    }

    private void costApply(AppUser u, boolean one, long chatId) {
        job(chatId, "xizmat xarajatlarini yozish", r -> {
            var o = costs.apply(r, one);
            boolean stopped = r.stopped();
            if (!one && !stopped) cfg.setServiceCosts(true);   // to'xtatilgan yoki statya topilmagan bo'lsa — yoqilmaydi
            audit.log(u.getId(), "ADESK_XIZMAT", "settings", null, (one ? "sinov: " : "hammasi: ") + o.created() + " yangi, " + o.updated() + " yangilandi, " + o.failed() + " xato, to'lov " + o.paid() + "/" + o.payFailed() + "/" + o.payLeft());
            if (one) {
                if (o.sample().isEmpty()) sender.send(chatId, o.failed() > 0 ? "⚠️ Sinov yozuvi o'tmadi — sababi 📒 Adesk → ⚠️ Xatolar'da." : "ℹ️ Sinovga mos xizmat topilmadi.", costBack());
                else sender.send(chatId, "🧪 <b>Sinov yozuvi Adesk'ka yozildi</b>\n\n" + esc(o.sample()) + " · " + o.date().format(DF) + " · <b>" + sum(o.tiyin())
                        + "</b> so'm\n\nAdesk → Баланс, " + o.date().format(DateTimeFormatter.ofPattern("MM.yyyy")) + " oyi: Пассивы aynan shu summaga kamayishi, Кредиторская задолженность o'zgarmasligi kerak.",
                        inline(List.of(irow(btn("🗑 O'chirish", "a:addb:scd"), btn("⬅️ Orqaga", COST)))));
                return;
            }
            sender.send(chatId, (stopped || o.failed() + o.left() + o.payFailed() + o.payLeft() > 0 ? "⚠️" : "✅") + (stopped ? " <b>To'xtatildi, avtomatik yozish yoqilmadi</b>" : " <b>Xizmat xarajatlari yozildi</b>") + "\n\n• Yangi: <b>" + o.created() + "</b> ta\n• Yangilandi: <b>"
                    + o.updated() + "</b> ta\n• Olib tashlandi: <b>" + o.removed() + "</b> ta\n• Xato: <b>" + o.failed() + "</b> ta\n• To'lov tuzatildi: <b>" + o.paid() + "</b> ta"
                    + (o.left() + o.payLeft() > 0 ? "\n\nQolgani: <b>" + o.left() + "</b> ta xizmat, <b>" + o.payLeft() + "</b> ta to'lov. Sababini 📒 Adesk → ⚠️ Xatolar'da ko'ring, keyin qayta bosing." : ""), costBack());
        });
    }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup costBack() { return inline(List.of(irow(btn("⬅️ Orqaga", COST)))); }

    private static String kind(AdeskBalanceService.Payee p) {
        if (p.services() == 0) return p.goods() ? "Tovar priyomkasi bor — xarajat ikki marta bo'lishi mumkin" : "Xizmat priyomkasi yo'q";
        if (p.purchases() > 0) return "Xizmat haqi «Закупка» statyasida to'langan";
        return p.payments() == 0 ? "Xizmat olingan, to'lanmagan" : "Xizmat va to'lov bor";
    }

    private void screen(long chatId, int msgId) {
        int[] c = debts.counts();
        Long t = total();
        String s = "💳 <b>Eski qarzlar</b>\n\nAdesk'da yo'q qarzlar kontragentlar hisobiga qo'shiladi. Pul, tushum va foydaga yozilmaydi.\n" + RULE
                + "\n<b>1. " + cfg.start().format(DF) + " gacha bo'lgan qarzlar</b>\nJami: " + (t == null ? "hali hisoblanmagan" : "<b>" + sum(t) + "</b> so'm (MoySklad bilan teng)")
                + "\nAdesk'da: <b>" + c[0] + "</b> ta\n\n<b>2. Qarz korrektirovkalari</b>\nHolat: " + (cfg.debtCorrections() ? "🟢 yoqiq" : "⚪ o'chiq")
                + "\nAdesk'da: <b>" + c[1] + "</b> ta" + (c[2] > 0 ? "\n\n⚠️ Xato: <b>" + c[2] + "</b> ta" : "")
                + "\n\n<i>Xodimlar qarzi va hisoblangan ish haqi o'tmaydi.</i>\nAmalni tanlang:";
        List<List<InlineKeyboardButton>> kb = new ArrayList<>();
        kb.add(irow(btn("🧮 Hisoblash", "a:addb:tot")));
        if (t != null) kb.add(irow(btn("🧪 1 ta yozuv", "a:addb:one"), btn("✅ Hammasi", "a:addb:all")));
        kb.add(irow(btn("📝 Korrektirovka: " + (cfg.debtCorrections() ? "o'chirish" : "yoqish"), "a:addb:adj")));
        if (c[0] + c[1] > 0) kb.add(irow(btn("🗑 Adesk'dan o'chirish", "a:addb:del")));
        kb.add(irow(btn("👤 To'lov egalari", "a:addb:pa"), btn("📦 Ombor hujjatlari", STOCK)));
        kb.add(irow(btn("⚖️ Balans farqi", "a:addb:bal"), btn("🧰 Xizmat xarajatlari", COST)));
        kb.add(irow(btn("🟰 Tenglik", LEVEL)));
        kb.add(irow(btn("⬅️ Orqaga", "a:adt")));
        if (msgId > 0) sender.edit(chatId, msgId, s, inline(kb)); else sender.send(chatId, s, inline(kb));
    }

    private void job(long chatId, String stage, Consumer<AdeskRun> body) {
        boolean started = runner.requestJob(stage, r -> {
            try { body.accept(r); level.follow(r); }
            catch (Exception e) {
                log.warn("Adesk qarz ({}): {}", stage, e.toString());
                sender.send(chatId, "⚠️ Bajarilmadi — " + esc(String.valueOf(e.getMessage())), back());
            }
            if (!r.levelWarnings.isEmpty()) sender.send(chatId, AdeskRunner.levelText(r.levelWarnings));
            if (r.capital() != 0) sender.send(chatId, "⚖️ <b>Adesk balansi</b>" + AdeskRunner.capitalText(r, cfg.start()));   // xatoda ham: bir qismi yozilgan bo'lishi mumkin
        });
        sender.send(chatId, started ? "⏳ Bajarilmoqda (1–10 daqiqa). Natija shu yerga keladi." : "⏳ Sinxron yurmoqda — tugagach qayta bosing.");
    }

    private Long total() {
        String v = cfg.get(AdeskConfig.DEBT_TOTAL).orElse("").trim();
        try { return v.isEmpty() ? null : Long.valueOf(v); } catch (NumberFormatException e) { return null; }
    }

    private static org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup back() { return inline(List.of(irow(btn("⬅️ Orqaga", BACK)))); }

    private static String sum(long tiyin) { return (tiyin < 0 ? "−" : "") + fmtTiyin(Math.abs(tiyin)); }
}

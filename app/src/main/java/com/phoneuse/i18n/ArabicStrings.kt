package com.phoneuse.i18n

/**
 * Arabic text for [tr]. Every key is the exact English string the code passes to [tr]; a string with no entry
 * stays English, so the app never shows a blank. Text with a changing part (a number, a name) goes through
 * [templates]. Names and identifiers the app or the model rely on are left in English on purpose.
 */
object ArabicStrings {
    private val exact: Map<String, String> by lazy {
        HashMap<String, String>(1024).apply {
            putAll(arabicErrors)
            putAll(arabicPermissions)
            putAll(arabicChat)
            putAll(arabicHome)
            putAll(arabicSettings)
            putAll(arabicRoutines)
            putAll(arabicRuntime)
        }
    }

    private class Template(val regex: Regex, val build: (MatchResult) -> String)

    /** A captured part of a template: its Arabic text when it has an entry, otherwise as written. */
    private fun part(text: String): String = exact[text] ?: text

    /** Arabic number agreement: 1 and 2 have their own forms, 3 to 10 take the plural, 11 and up the singular. */
    private fun plural(n: Int, one: String, two: String, few: String, many: String): String = when {
        n == 1 -> one
        n == 2 -> two
        n in 3..10 -> "$n $few"
        else -> "$n $many"
    }

    private val templates: List<Template> = listOf(
        Template(Regex("(.+) permission needed")) { "صلاحية «${part(it.groupValues[1])}» مطلوبة" },
        Template(Regex("(.+) permission request")) { "طلب صلاحية «${part(it.groupValues[1])}»" },
        Template(Regex("(.+) permission wasn't turned on")) { "لم يتم تفعيل صلاحية «${part(it.groupValues[1])}»" },
        Template(Regex("(.+) permission wasn't allowed")) { "لم يُسمح بصلاحية «${part(it.groupValues[1])}»" },
        Template(Regex("Allow (.+) permission in Settings")) { "اسمح بصلاحية «${part(it.groupValues[1])}» من الإعدادات" },
        Template(Regex("(\\d{1,9}) seconds")) {
            plural(it.groupValues[1].toInt(), "ثانية واحدة", "ثانيتان", "ثوانٍ", "ثانية")
        },
        Template(Regex("(\\d{1,9}) min")) { "${it.groupValues[1]} دقيقة" },
        Template(Regex("(\\d{1,9}) h (\\d{1,9}) min")) { "${it.groupValues[1]} س ${it.groupValues[2]} د" },
        Template(Regex("Working · step (\\d{1,9})")) { "جارٍ العمل · الخطوة ${it.groupValues[1]}" },
        Template(Regex("Step (\\d{1,9})")) { "الخطوة ${it.groupValues[1]}" },
        Template(Regex("(\\d{1,9}) on")) { "${it.groupValues[1]} مفعّلة" },
        Template(Regex("(\\d{1,9}) found")) { "تم العثور على ${it.groupValues[1]}" },
        Template(Regex("(\\d{1,9}) stored")) { "${it.groupValues[1]} محفوظ" },
        Template(Regex("(\\d{1,9}) tools")) { "${it.groupValues[1]} أداة" },
        Template(Regex("(\\d{1,9}) results")) { "${it.groupValues[1]} نتائج" },
        Template(Regex("(\\d{1,9}) tasks finished")) { "انتهت ${it.groupValues[1]} مهام" },
        Template(Regex("(\\d{1,9}) conversations")) { "${it.groupValues[1]} محادثات" },
        Template(Regex("(\\d{1,9}) conversations · (\\d{1,9}) attachments")) { "${it.groupValues[1]} محادثات · ${it.groupValues[2]} مرفقات" },
        Template(Regex("(\\d{1,9}) chars")) { "${it.groupValues[1]} حرفاً" },
        Template(Regex("(\\d{1,9}) more")) { "+${it.groupValues[1]} إضافية" },
        Template(Regex("Show (\\d{1,9}) more")) { "عرض ${it.groupValues[1]} إضافية" },
        Template(Regex("Sources · (\\d{1,9})")) { "المصادر · ${it.groupValues[1]}" },
        Template(Regex("Libraries · (\\d{1,9})")) { "المكتبات · ${it.groupValues[1]}" },
        Template(Regex("All (\\d{1,9})")) { "الكل (${it.groupValues[1]})" },
        Template(Regex("Photo (\\d{1,9})")) { "صورة ${it.groupValues[1]}" },
        Template(Regex("Delete (\\d{1,9}) chats\\?")) { "حذف ${it.groupValues[1]} محادثات؟" },
        Template(Regex("No setting matches ‘(.+)’\\.")) { "لا توجد إعدادات تطابق «${it.groupValues[1]}»." },
        Template(Regex("No memories match ‘(.+)’\\.")) { "لا توجد ذكريات تطابق «${it.groupValues[1]}»." },
        Template(Regex("(.+) connected")) { "تم ربط ${it.groupValues[1]}" },
        Template(Regex("Disconnect (.+)\\?")) { "فصل اتصال ${it.groupValues[1]}؟" },
        Template(Regex("Remove (.+)\\?")) { "إزالة ${it.groupValues[1]}؟" },
        Template(Regex("Paste your (.+) API key")) { "الصق مفتاح ${it.groupValues[1]} API الخاص بك" },
        Template(Regex("The key is checked with (.+), then kept encrypted on this phone\\.")) {
            "يُفحص المفتاح لدى ${it.groupValues[1]} ثم يُحفظ مشفّراً على هاتفك."
        },
        Template(Regex("Couldn't reach (.+)\\. Check the network\\.")) { "تعذّر الوصول إلى ${it.groupValues[1]}. تحقق من الشبكة." },
        Template(Regex("(.+) didn't accept this key\\. Check that it was copied whole\\.")) {
            "لم يقبل ${it.groupValues[1]} هذا المفتاح. تأكد من نسخه كاملاً."
        },
        Template(Regex("Saved to Downloads · (.+)")) { "تم الحفظ في التنزيلات · ${it.groupValues[1]}" },
        Template(Regex("Saved · (.+)")) { "تم الحفظ · ${it.groupValues[1]}" },
        Template(Regex("Deleted · (.+)")) { "تم الحذف · ${it.groupValues[1]}" },
        Template(Regex("Call (.+)\\?")) { "الاتصال بـ ${it.groupValues[1]}؟" },
        Template(Regex("Send this text to (.+)\\?")) { "إرسال هذه الرسالة إلى ${it.groupValues[1]}؟" },
        Template(Regex("Set an alarm for (.+)\\?")) { "ضبط منبّه للساعة ${it.groupValues[1]}؟" },
        Template(Regex("Start a (.+) timer\\?")) { "بدء مؤقّت لمدة ${it.groupValues[1]}؟" },
        Template(Regex("Ran routine '(.+)'")) { "تم تشغيل الروتين «${it.groupValues[1]}»" },
        Template(Regex("Routine · (.+)")) { "روتين · ${it.groupValues[1]}" },
        Template(Regex("Runs after unlock · (.+)")) { "يعمل بعد فتح القفل · ${it.groupValues[1]}" },
        Template(Regex("Make a routine: (.+)")) { "أنشئ روتيناً: ${it.groupValues[1]}" },
        Template(Regex("When I arrive at (.+)")) { "عند وصولي إلى ${it.groupValues[1]}" },
        Template(Regex("When I leave (.+)")) { "عند مغادرتي ${it.groupValues[1]}" },
        Template(Regex("When Wi-Fi '(.+)' connects")) { "عند الاتصال بشبكة الواي فاي «${it.groupValues[1]}»" },
        Template(Regex("When '(.+)' connects")) { "عند اتصال «${it.groupValues[1]}»" },
        Template(Regex("Open (.+)")) { "فتح ${it.groupValues[1]}" },
        Template(Regex("Opened (.+)")) { "تم فتح ${it.groupValues[1]}" },
        Template(Regex("Couldn't open (.+)")) { "تعذّر فتح ${it.groupValues[1]}" },
        Template(Regex("Tomorrow (.+)")) { "غداً ${it.groupValues[1]}" },
        Template(Regex("As of (\\d{1,9}) min ago")) { "قبل ${it.groupValues[1]} دقيقة" },
        Template(Regex("As of (\\d{1,9}) h ago")) { "قبل ${it.groupValues[1]} ساعة" },
        Template(Regex("As of (\\d{1,9}) days ago")) { "قبل ${it.groupValues[1]} أيام" },
        Template(Regex("resets in (\\d{1,9}) min")) { "يتجدد بعد ${it.groupValues[1]} دقيقة" },
        Template(Regex("resets in (\\d{1,9}) h")) { "يتجدد بعد ${it.groupValues[1]} ساعة" },
        Template(Regex("resets in (\\d{1,9}) days")) { "يتجدد بعد ${it.groupValues[1]} أيام" },
        Template(Regex("(\\d{1,9}) memories saved")) { "تم حفظ ${it.groupValues[1]} ذكريات" },
        Template(Regex("(\\d{1,9}) memories restored")) { "تمت استعادة ${it.groupValues[1]} ذكريات" },
        Template(Regex("(\\d{1,9}) memories undone")) { "تم التراجع عن ${it.groupValues[1]} ذكريات" },
        Template(Regex("(\\d{1,9}) memories forgotten")) { "تم نسيان ${it.groupValues[1]} ذكريات" },
        Template(Regex("Enable (.+)")) { "تفعيل ${it.groupValues[1]}" },
        Template(Regex("(.+) permissions")) { "صلاحيات ${it.groupValues[1]}" },
        Template(Regex("Due (.+)")) { "الموعد: ${it.groupValues[1]}" },
        Template(Regex("‘(.+)’ will be deleted\\. Chat history stays\\.")) { "سيُحذف «${it.groupValues[1]}» مع بقاء سجل المحادثات." },
        Template(Regex("“(.+)” and all its messages will be deleted\\. This can't be undone\\.")) {
            "سيُحذف «${it.groupValues[1]}» وجميع رسائله نهائياً دون إمكانية الاسترجاع."
        },
        Template(Regex("Notifications from (.+)")) { "إشعارات من ${it.groupValues[1]}" },
    )

    fun translate(en: String): String {
        exact[en]?.let { return it }
        for (template in templates) {
            template.regex.matchEntire(en)?.let { return template.build(it) }
        }
        return en
    }
}

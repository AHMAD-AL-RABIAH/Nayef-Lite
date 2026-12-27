package com.phoneuse.nayef.localai

/** Curated top-tier ungated on-device models (.litertlm) from Hugging Face litert-community. */
data class LocalModelSpec(
    val id: String,
    val nameAr: String,
    val nameEn: String,
    val badgeAr: String,
    val descriptionAr: String,
    val sizeLabel: String,
    val minRamGb: Int,
    val fileName: String,
    val downloadUrl: String,
    val preferGpu: Boolean = true,
)

object LocalModelCatalog {
    val models: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = "gemma-4-e4b-local",
            nameAr = "Gemma 4 E4B (الأقوى والأنسب لجهازك)",
            nameEn = "Gemma 4 E4B IT",
            badgeAr = "القمة الشاملة · عربي ممتاز",
            descriptionAr = "أقوى نموذج محلي متعدد المهام من جوجل، مثالي لجهازك بذاكرة 12GB RAM للغة العربية والمحادثة الذكية وتنفيذ الأوامر بدون إنترنت.",
            sizeLabel = "3.66 GB",
            minRamGb = 8,
            fileName = "gemma-4-E4B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
            preferGpu = true,
        ),
        LocalModelSpec(
            id = "gemma-4-e2b-local",
            nameAr = "Gemma 4 E2B (سريع ومتوازن)",
            nameEn = "Gemma 4 E2B IT",
            badgeAr = "متوازن وسريع",
            descriptionAr = "نسخة أخف وأسرع من Gemma 4 باستجابة فورية واستهلاك أقل للبطارية مع دعم قوي للعربية والإنجليزية.",
            sizeLabel = "2.6 GB",
            minRamGb = 6,
            fileName = "gemma-4-E2B-it.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            preferGpu = true,
        ),
        LocalModelSpec(
            id = "phi-4-mini-reasoning-local",
            nameAr = "Phi-4 Mini Reasoning (البرمجة والتفكير)",
            nameEn = "Phi-4 Mini Reasoning",
            badgeAr = "بطل البرمجة والمنطق",
            descriptionAr = "نموذج مايكروسوفت المتفوق في كتابة الأكواد والرياضيات والتفكير المنطقي المتسلسل محلياً على الهاتف.",
            sizeLabel = "2.5 GB",
            minRamGb = 6,
            fileName = "phi-4-mini-reasoning.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Phi-4-mini-reasoning/resolve/main/model.litertlm",
            preferGpu = true,
        ),
        LocalModelSpec(
            id = "deepseek-r1-qwen-1.5b-local",
            nameAr = "DeepSeek-R1 1.5B (تحليل وتفكير عميق)",
            nameEn = "DeepSeek-R1 Distill Qwen 1.5B",
            badgeAr = "تفكير عميق خفيف",
            descriptionAr = "نموذج DeepSeek-R1 المقطّر، يحلّل المشكلات خطوة بخطوة بحجم متوسط وسرعة ممتازة.",
            sizeLabel = "1.8 GB",
            minRamGb = 4,
            fileName = "DeepSeek-R1-Distill-Qwen-1.5B.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.litertlm",
            preferGpu = false,
        ),
        LocalModelSpec(
            id = "qwen-2.5-1.5b-local",
            nameAr = "Qwen 2.5 1.5B (ممتاز للعربية والمهام اليومية)",
            nameEn = "Qwen 2.5 1.5B Instruct",
            badgeAr = "عربي سريع",
            descriptionAr = "نموذج علي بابا الممتاز في اللغة العربية والأوامر اليومية السريعة واستهلاك الذاكرة المنخفض.",
            sizeLabel = "1.6 GB",
            minRamGb = 4,
            fileName = "Qwen2.5-1.5B-Instruct.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            preferGpu = false,
        ),
        LocalModelSpec(
            id = "qwen-3-0.6b-local",
            nameAr = "Qwen 3 0.6B (فائق السرعة والخفة)",
            nameEn = "Qwen 3 0.6B",
            badgeAr = "فائق السرعة · 600MB",
            descriptionAr = "أخف وأسرع نموذج من الجيل الثالث Qwen 3 للتجربة الفورية والاستجابة خلال أجزاء من الثانية.",
            sizeLabel = "0.6 GB",
            minRamGb = 3,
            fileName = "Qwen3-0.6B.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            preferGpu = true,
        ),
    )

    fun byId(id: String): LocalModelSpec? = models.firstOrNull { it.id == id }
}

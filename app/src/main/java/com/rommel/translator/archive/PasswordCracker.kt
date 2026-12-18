package com.rommel.translator.archive

import java.io.File

/**
 * 简单压缩包密码尝试（仅用于恢复自己或已获授权的压缩包）。
 *
 * 候选密码顺序：
 * 0. preferred（如密码本里已经记住的密码，原样尝试；onlyPreferred 时只用这部分）
 * 1. 内置常见弱口令字典（英文、数字、中文、拼音），以及围绕字典词与压缩包名的常见变形
 *    （大小写、首字母大写、加 123/520/1314 等后缀或前缀）
 * 2. 纯数字穷举（默认 1~4 位，可在 Options 中调高）
 * 3. 纯小写字母穷举（默认 1~3 位，可在 Options 中调高）
 *
 * 说明：10 位以内的完整字符空间（尤其是中文）无法穷举，这里只覆盖弱口令与常见模式，
 * 所有候选密码长度都不超过 10。
 */
object PasswordCracker {

    const val MAX_LENGTH = 10
    /** 密码本里记住的密码允许更长（不强求是常见简单密码） */
    const val MAX_PREFERRED_LENGTH = 64

    data class Options(
        /** 是否使用内置常见弱口令字典 */
        val includeDictionary: Boolean = true,
        /** 纯数字穷举的最大位数（0 表示不穷举，内部上限 6 位，再大会非常耗时） */
        val maxDigits: Int = 4,
        /** 纯小写字母穷举的最大位数（0 表示不穷举，内部上限 4 位） */
        val maxLowercase: Int = 2,
        /** 额外优先尝试的候选（例如用户自定义提示词），同样会做常见变形 */
        val extra: List<String> = emptyList(),
        /** 最优先尝试的密码（如密码本里记住的常用密码），原样尝试、不做变形 */
        val preferred: List<String> = emptyList(),
        /** 只尝试 preferred 中已有的密码（密码本），不生成字典变形与穷举候选 */
        val onlyPreferred: Boolean = false
    )

    data class Result(
        val password: String?,
        val tried: Int,
        val totalEstimate: Int,
        /** 压缩包是否加密（即是否需要密码） */
        val encrypted: Boolean = false
    ) {
        val found: Boolean get() = password != null
    }

    /** 常见弱口令：英文、数字、常见拼音与中文密码（长度均不超过 10） */
    private val builtInPasswords: List<String> = listOf(
        // 常见数字
        "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
        "00", "11", "22", "66", "88", "99", "111", "222", "333", "444", "555", "666", "777", "888", "999", "000",
        "123", "321", "456", "654", "789", "987", "520", "521", "1314", "7758", "5252",
        "1234", "4321", "0000", "1111", "2222", "3333", "4444", "5555", "6666", "7777", "8888", "9999",
        "1212", "1313", "1414", "5200", "5210", "2013", "2014", "2020", "2021", "2022", "2023", "2024", "2025", "2026",
        "12345", "54321", "123321", "112233", "123123", "121212", "520520", "521521", "201314", "1314520",
        "123456", "1234567", "12345678", "123456789", "1234567890", "0123456789", "987654321", "102030",
        "654321", "111111", "222222", "333333", "444444", "555555", "666666", "777777", "888888", "999999", "000000",
        "5201314", "5211314", "7758521", "7758258", "1314521", "2015213", "1314000", "520000",
        "147258", "258369", "147369", "258147", "369258", "147258369", "741852963", "963852741", "789456123",
        "159357", "951753", "31415926", "271828", "1415926", "102030", "110120", "10086", "10010", "95588",
        "123qwe", "qwe123", "123asd", "asd123", "123zxc", "zxc123", "123abc", "abc123", "a123456", "123456a",
        "aa123456", "abc123456", "abc12345", "a123456789", "q1w2e3r4", "1q2w3e4r", "1qaz2wsx", "1qaz2wsx3edc",
        "qazwsx", "qazwsxedc", "zaq12wsx", "qweasd", "qweasdzxc", "q1w2e3", "1q2w3e", "zxcasd", "asdzxc",
        // 常见英文
        "password", "pass", "passwd", "passw0rd", "p@ssw0rd", "password1", "password123",
        "admin", "admin123", "administrator", "root", "root123", "toor", "user", "user123", "guest",
        "qwerty", "qwerty123", "qwertyuiop", "qweasd", "asdf", "asdfgh", "asdfghjkl", "zxcv", "zxcvbn", "zxcvbnm",
        "abc", "abcd", "abcde", "abcdef", "abcdefg", "abcdefgh", "abcabc",
        "iloveyou", "iloveu", "love", "loveyou", "loveme", "love123", "love520", "love1314",
        "hello", "hello123", "hi", "hi123", "test", "test123", "testing", "demo", "demo123",
        "monkey", "dragon", "master", "welcome", "login", "secret", "sunshine", "princess",
        "football", "baseball", "superman", "batman", "trustno1", "letmein", "whatever", "freedom",
        "happy", "happy123", "lucky", "lucky123", "money", "money123", "power", "forever", "friend",
        "angel", "family", "computer", "internet", "samsung", "apple", "google", "microsoft", "windows",
        "qq", "qq123", "qq123456", "wechat", "weixin", "douyin", "tiktok", "bilibili", "baidu",
        "game", "games", "player", "gamer", "minecraft", "steam", "wow", "dota", "lol", "csgo", "gta5",
        "No1", "no1", "no123", "goodluck", "good", "good123", "nice", "ok", "ok123",
        // 常见拼音
        "woaini", "woaini520", "woaini1314", "woainima", "woxihuanni", "xihuanni", "xihuan",
        "ai", "aini", "aini520", "aini1314", "ai520", "ai1314", "aiwo",
        "nihaoma", "nihao", "nihao123", "woshishui", "wodemima", "mima", "mima123",
        "wode", "wode520", "wode1314", "baobei", "baobao", "laopo", "laogong", "laopo520",
        "zhang", "wang", "li", "liu", "chen", "yang", "zhao", "huang", "zhou", "wu",
        "zhangsan", "lisi", "wangwu", "zhaoliu", "xiaoming", "xiaohong", "xiaohua",
        "shengri", "shengri520", "shengrikuaile", "kuaile", "kaixin", "xingfu", "pingan",
        "pengyou", "jiaren", "jia", "ren", "zhongguo", "beijing", "shanghai", "guangzhou",
        "wansui", "gongxi", "facai", "woyaofacai", "youxi", "diannao", "shouji", "mima",
        // 常见中文
        "爱", "爱1", "爱你", "爱你520", "爱你1314", "爱你一万年", "我爱你", "我爱你520", "我爱你1314",
        "我爱你一万年", "我喜欢你", "你是我的唯一", "你是我的一切", "想你", "想念你", "想你了",
        "一生一世", "一世一生", "一生所爱", "一生有你", "一辈子", "在一起", "永远爱你", "永远",
        "亲爱的", "宝贝", "宝宝", "老婆", "老公", "媳妇", "亲爱的老婆", "亲爱的老公",
        "傻瓜", "大笨蛋", "笨蛋", "小笨蛋", "小可爱", "小宝贝", "小心肝", "心上人", "最爱",
        "唯一", "快乐", "开心", "幸福", "平安", "健康", "发财", "好运", "幸运", "秘密", "密码",
        "你好", "再见", "朋友", "家人", "父亲", "母亲", "爸爸", "妈妈", "哥哥", "姐姐", "弟弟", "妹妹",
        "中国", "北京", "上海", "广州", "深圳", "游戏", "电脑", "手机", "生日", "生日快乐",
        "天天开心", "平安喜乐", "万事如意", "恭喜发财", "财源广进", "一帆风顺", "心想事成",
        "岁岁平安", "年年有余", "白头偕老", "心心相印", "执子之手", "与子偕老", "不离不弃",
        "此生唯一", "爱你到永远", "想你每一天", "我的生日", "我的秘密", "我的密码",
        "小样", "死鬼", "讨厌", "喜欢你", "我爱老婆", "我爱老公", "老婆我爱你", "老公我爱你"
    )

    private val suffixes = listOf(
        "123", "1234", "123456", "123456789", "520", "521", "1314", "5201314", "1314520",
        "888", "666", "999", "000", "111", "007", "1", "01", "12", "16", "18", "20", "21", "88", "99"
    )

    private val prefixes = listOf("520", "521", "1314", "a", "123", "woai", "ai", "love")

    /** 生成候选密码序列（已去重，长度 1~10） */
    fun candidates(archiveName: String, options: Options = Options()): Sequence<String> = sequence {
        val seen = HashSet<String>()
        for (c in options.preferred) {
            if (c.isNotEmpty() && c.length <= MAX_PREFERRED_LENGTH && seen.add(c)) yield(c)
        }
        if (options.onlyPreferred) return@sequence
        for (c in dictionaryAndDeformed(archiveName, options)) {
            if (seen.add(c)) yield(c)
        }
        val maxDigits = options.maxDigits.coerceIn(0, 6)
        for (len in 1..maxDigits) {
            val limit = pow(10, len)
            for (n in 0 until limit) {
                val c = n.toString().padStart(len, '0')
                if (seen.add(c)) yield(c)
            }
        }
        val maxLower = options.maxLowercase.coerceIn(0, 4)
        for (len in 1..maxLower) {
            val limit = pow(26, len)
            for (n in 0 until limit) {
                val c = toLowerAlpha(n, len)
                if (seen.add(c)) yield(c)
            }
        }
    }

    /** 粗略估计候选总数，用于进度百分比 */
    fun estimateTotal(archiveName: String, options: Options = Options()): Int {
        val preferredCount = options.preferred
            .filter { it.isNotEmpty() && it.length <= MAX_PREFERRED_LENGTH }
            .toSet().size.toLong()
        if (options.onlyPreferred) return preferredCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        var total = preferredCount
        total += dictionaryAndDeformed(archiveName, options).size.toLong()
        val maxDigits = options.maxDigits.coerceIn(0, 6)
        for (len in 1..maxDigits) total += pow(10, len)
        val maxLower = options.maxLowercase.coerceIn(0, 4)
        for (len in 1..maxLower) total += pow(26, len)
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * 尝试用候选密码解开压缩包，返回第一个能通过校验的密码。
     * 压缩包未加密时返回 password=null、tried=0。
     */
    fun crack(
        archive: File,
        format: ArchiveFormat,
        archiveName: String,
        volumeFiles: List<File> = emptyList(),
        options: Options = Options(),
        isCancelled: () -> Boolean = { false },
        onProgress: (tried: Int, totalEstimate: Int, candidate: String) -> Unit = { _, _, _ -> }
    ): Result {
        // 伪装包（前置数据 + ZIP / 7z / RAR）只整理一次，避免每个候选都复制一遍
        var probeFormat = ArchivePreparer.sniffFormat(archive) ?: format
        var normalized: File? = ArchiveExtractor.normalizeZipWithPrefix(archive)
        if (normalized != null) probeFormat = ArchiveFormat.ZIP
        var source = normalized ?: archive
        var embeddedTemp: File? = null
        if (normalized == null && ArchivePreparer.sniffFormat(archive) == null) {
            val embedded = ArchivePreparer.findEmbeddedArchive(archive)
            if (embedded != null) {
                val slice = ArchivePreparer.sliceFrom(archive, embedded.offset)
                if (slice != null) {
                    embeddedTemp = slice
                    source = slice
                    probeFormat = embedded.format
                }
            }
        }
        try {
            ArchiveProbe(source, probeFormat, volumeFiles).use { probe ->
                if (!probe.isEncrypted()) return Result(null, 0, 0, encrypted = false)
                val total = estimateTotal(archiveName, options)
                var tried = 0
                for (candidate in candidates(archiveName, options)) {
                    if (isCancelled()) return Result(null, tried, total, encrypted = true)
                    tried++
                    onProgress(tried, total, candidate)
                    if (probe.accepts(candidate)) {
                        return Result(candidate, tried, total, encrypted = true)
                    }
                }
                return Result(null, tried, total, encrypted = true)
            }
        } finally {
            normalized?.delete()
            embeddedTemp?.delete()
        }
    }

    private fun dictionaryAndDeformed(archiveName: String, options: Options): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        fun add(word: String) {
            if (word.isNotEmpty() && word.length <= MAX_LENGTH && word.none { it.isWhitespace() }) {
                out.add(word)
            }
        }

        fun addCaseVariants(base: String) {
            if (base.isEmpty() || base.length > MAX_LENGTH) return
            add(base)
            val lower = base.lowercase()
            add(lower)
            add(base.uppercase())
            add(lower.replaceFirstChar { it.uppercase() })
        }

        fun addVariants(base: String) {
            if (base.isEmpty() || base.length > MAX_LENGTH) return
            addCaseVariants(base)
            val lower = base.lowercase()
            for (s in suffixes) {
                add(lower + s)
                add(base + s)
            }
            for (p in prefixes) {
                add(p + lower)
                add(p + base)
            }
        }

        // 内置字典数量大：只做大小写变形，避免候选数量膨胀导致慢格式（RAR/7z）耗时过长
        if (options.includeDictionary) {
            for (p in builtInPasswords) addCaseVariants(p)
        }
        // 额外词与压缩包名只做少量常见变形
        for (p in options.extra) addVariants(p)

        // 根据压缩包文件名猜测（例如压缩包名本身、去掉扩展名后的各个片段）
        val rawName = archiveName.substringAfterLast('/').substringAfterLast('\\')
        val stem = if (rawName.contains('.')) rawName.substringBeforeLast('.') else rawName
        val derivedBases = LinkedHashSet<String>()
        if (stem.isNotEmpty()) derivedBases.add(stem)
        stem.split(' ', '_', '-', '.', '(', ')', '[', ']')
            .filter { it.length in 2..MAX_LENGTH }
            .forEach { derivedBases.add(it) }
        derivedBases.take(8).forEach { addVariants(it) }

        return out
    }

    private fun pow(base: Int, exp: Int): Int {
        var r = 1
        repeat(exp) { r *= base }
        return r
    }

    private fun toLowerAlpha(n: Int, len: Int): String {
        val chars = CharArray(len)
        var v = n
        for (i in len - 1 downTo 0) {
            chars[i] = ('a' + v % 26)
            v /= 26
        }
        return String(chars)
    }
}

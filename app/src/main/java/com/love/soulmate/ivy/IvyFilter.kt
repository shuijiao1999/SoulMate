package com.love.soulmate.ivy

/**
 * 青藤候选人过滤。纯函数为主，方便测。
 * 规则来源：用户 2026-11-27 的原话（口径现由全局 Features.typeAgeMin 等配置）。
 *
 * ── 用户原话 ──
 * 「主页得有照片, 照片符合我的喜好。我喜欢的女生: 比较瘦, 长相甜美, 可爱类型,
 *   最好喜欢二次元, cos, 身高170以下, 155以上, 年龄24以上, 26以下.」
 *
 * ── 分两段过滤（关键设计）──
 *   列表阶段（[checkList]）  ：只要一条 `user_other_info` 文案就能判年龄/城市，
 *                              零成本，先把明显不对的人刷掉，省掉进主页的十几秒。
 *   主页阶段（[checkProfile]）：年龄以 `age_and_school`（「25岁 · 学校」）为准，
 *                              再叠人像分（视觉模型打分）。
 *
 * ── 一条铁律：解析失败一律放行，不要拒 ──
 * 列表里「01年 · 上海 · 新加入嘉宾」这种没有年龄、没有城市的人很多。
 * 在这里拒掉等于把一整批真人丢掉；放行到主页，主页会给出准确岁数。
 * 只有**读到了、而且确实不符**才拒。
 */
object IvyFilter {

    /** 列表阶段就能判的（不进主页） */
    data class ListVerdict(
        /** 年龄，解析失败 null */
        val age: Int?,
        /** 城市，如「上海」；解析失败 "" */
        val city: String,
        /** 是否通过列表阶段 */
        val ok: Boolean,
        /** 不通过的原因，给日志用 */
        val why: String = "",
    )

    /**
     * 城市 → 省（直辖市自己就是省级）。
     *
     * ★ 为什么这里另有一份，而不是用 `Replier.CITY_PROVINCE`：
     *   那一份是 private，Q2 的范围只允许动 Portrait / Features / IvyFilter，
     *   不动 Replier。所以这里复制一份**只覆盖青藤常见城市**的表，
     *   判断目标也不同：那里判的是 `Replier.regions`（Soul 的全局配置），
     *   这里判的是全局「我喜欢类型」的 [com.love.soulmate.engine.Features.typeRegions]。
     *   以后要合并时，把两张表并到 Replier 里暴露一个 public 版本即可。
     */
    private val CITY_PROVINCE = mapOf(
        // 江苏
        "南京" to "江苏", "苏州" to "江苏", "无锡" to "江苏", "常州" to "江苏",
        "南通" to "江苏", "徐州" to "江苏", "扬州" to "江苏", "镇江" to "江苏",
        "泰州" to "江苏", "盐城" to "江苏", "淮安" to "江苏", "连云港" to "江苏",
        "宿迁" to "江苏",
        // 浙江
        "杭州" to "浙江", "宁波" to "浙江", "温州" to "浙江", "嘉兴" to "浙江",
        "湖州" to "浙江", "绍兴" to "浙江", "金华" to "浙江", "衢州" to "浙江",
        "舟山" to "浙江", "台州" to "浙江", "丽水" to "浙江",
        // 其它省会/直辖市（默认配置用不上，但用户可能把 typeRegions 改成全国）
        "北京" to "北京", "天津" to "天津", "重庆" to "重庆",
        "合肥" to "安徽", "福州" to "福建", "厦门" to "福建", "南昌" to "江西",
        "济南" to "山东", "青岛" to "山东", "郑州" to "河南", "武汉" to "湖北",
        "长沙" to "湖南", "广州" to "广东", "深圳" to "广东", "东莞" to "广东",
        "成都" to "四川", "西安" to "陕西", "昆明" to "云南", "贵阳" to "贵州",
        "沈阳" to "辽宁", "大连" to "辽宁", "长春" to "吉林", "哈尔滨" to "黑龙江",
        "石家庄" to "河北", "太原" to "山西", "南宁" to "广西", "海口" to "海南",
    )

    /**
     * 城市是否落在 [regions]（省级）里。
     *
     * 三种情况：
     *   · 城市名本身就是省/直辖市（「上海」「江苏」）→ 直接比
     *   · 是市（「杭州」）→ 先归到省（「浙江」）再比
     *   · 认不出来（「新加入嘉宾」这种，或没见过的地名）→ **放行**，
     *     交给主页阶段再判。理由同上：格式变了不能把所有人刷掉。
     */
    fun regionAllowed(city: String, regions: Set<String>): Boolean {
        val c = city.trim()
        if (c.isEmpty()) return true
        if (regions.isEmpty()) return true
        // ① 本身就是省/直辖市
        if (regions.any { it == c }) return true
        // ② 归到省
        val province = regions.firstOrNull { c.contains(it) }
            ?: CITY_PROVINCE[c]
            ?: CITY_PROVINCE.entries.firstOrNull { c.startsWith(it.key) }?.value
            ?: return true    // ③ 认不出来 → 放行
        return province in regions
    }

    /**
     * 解析 `user_other_info`：「01年 · 上海 · 同行业 · 年薪20w+」。
     * 年龄段可能是「01年」（2001，两位年）或「25岁」。城市是第 2 段。
     * @param nowYear 当前年份（传进来方便测试）
     */
    fun parseListInfo(info: String, nowYear: Int): Pair<Int?, String> {
        val parts = info.split("·").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null to ""
        val age = parseAge(parts[0], nowYear)
        val city = parts.getOrNull(1)?.take(2) ?: ""   // 「上海」「杭州」取前两字；「新加入嘉宾」这类不是城市，调用方再用 regions 判
        return age to city
    }

    /**
     * 「01年」→ 25；「25岁」→ 25；其它 null（nowYear = 2026 时）。
     *
     * ── 两位年份到底是 19xx 还是 20xx（★ 和任务书原稿不同，已修）──
     * 原稿写的是直接按 2000+y 算：`nowYear - (2000 + y)`。
     * 这样「99年」会算成 `2026 - 2099 = -73`，被 `coerceAtLeast(0)` 夹成 **0 岁** ——
     * 一个 1999 年出生的人被读成 0 岁，日志里全是「年龄 0 不在 24-26」，
     * 排查时会以为解析彻底坏了，而实际结果是「碰巧拒对了」。
     *
     * 现在按「不能是未来年份」来定世纪：
     *   2000+y 还没到 → 是 19xx（99年 → 1999 → 27 岁）
     *   否则         → 20xx（01年 → 2001 → 25 岁）
     * 2030 年以后 30-99 这种两位数会被读成 19xx，但那时候用户早不在这个年龄段，
     * 而且青藤的年龄段只会是 00-1x，影响不到真实数据。
     */
    fun parseAge(s: String, nowYear: Int): Int? {
        val t = s.trim()
        val m1 = Regex("^(\\d{2})年$").find(t)
        if (m1 != null) {
            val y = m1.groupValues[1].toInt()
            val fullYear = if (2000 + y > nowYear) 1900 + y else 2000 + y
            return (nowYear - fullYear).coerceAtLeast(0)
        }
        val m2 = Regex("^(\\d{2})岁$").find(t)
        if (m2 != null) return m2.groupValues[1].toInt()
        return null
    }

    /**
     * 列表阶段过滤。
     * @param gender "女" / "男" / ""（未知当女处理，因为目前读不到）
     */
    fun checkList(
        info: String,
        gender: String,
        f: com.love.soulmate.engine.Features,
        nowYear: Int,
    ): ListVerdict {
        if (gender.isNotBlank() && gender != "女") return ListVerdict(null, "", false, "性别 $gender")
        val (age, city) = parseListInfo(info, nowYear)
        // ★ 年龄解析不了 → 放行到主页阶段（主页的 age_and_school 会给岁数）。
        //   不能在这里拒：拒了等于把「新加入嘉宾」这类没写年龄的真人全丢掉。
        if (age != null && (age < f.typeAgeMin || age > f.typeAgeMax)) {
            return ListVerdict(age, city, false, "年龄 $age 不在 ${f.typeAgeMin}-${f.typeAgeMax}")
        }
        // ★ 这里判的是全局「我喜欢类型」的 typeRegions（2026-11-28 起），不是 Soul 的 regions。
        //   两张表分开配：用户可能想让 Soul 只留上海、类型只留整个江浙沪。
        if (!regionAllowed(city, f.typeRegions)) {
            return ListVerdict(age, city, false, "城市 $city 不在 ${f.typeRegions}")
        }
        return ListVerdict(age, city, true)
    }

    /**
     * 主页阶段：年龄（age_and_school「25岁 · 学校」）+ 人像分
     *
     * @param aboutText 自我介绍长文。本版本**不参与判断**，只留给 Q3 当加分素材
     *   （想读二次元信号请用 [animeHints]）和日志排查用。
     */
    @Suppress("UNUSED_PARAMETER")
    fun checkProfile(
        ageAndSchool: String,
        aboutText: String,
        score: com.love.soulmate.llm.Portrait.Score?,
        f: com.love.soulmate.engine.Features,
        nowYear: Int,
    ): Pair<Boolean, String> {
        val age = parseAge(ageAndSchool.split("·").firstOrNull()?.trim() ?: "", nowYear)
        if (age != null && (age < f.typeAgeMin || age > f.typeAgeMax)) return false to "主页年龄 $age"
        if (score == null) return false to "没有人像分（没图或识别失败）"
        if (!f.ivyPortraitFilter) return true to "人像过滤已关"
        // 及格线用全局配置里的 typePortraitPass（默认 60，和 IvyPortrait.PASS_LINE_IVY 一致）
        val ok = IvyPortrait.passesIvy(
            score, f.typeAgeMin..f.typeAgeMax, f.typePortraitPass,
        )
        return ok to IvyPortrait.describeScoreIvy(score)
    }

    /** 自我介绍里的二次元信号，给 Q3 当加分素材（不是硬条件） */
    fun animeHints(about: String): List<String> {
        val kw = listOf(
            "二次元", "cos", "Cos", "COS", "番", "漫展", "B站", "bilibili",
            "动漫", "宅", "谷子", "痛包", "手办",
        )
        return kw.filter { about.contains(it) }
    }
}

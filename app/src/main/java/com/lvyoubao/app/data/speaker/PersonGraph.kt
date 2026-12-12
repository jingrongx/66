package com.lvyoubao.app.data.speaker

/**
 * 本机人物档案关系图（纯 Kotlin，可 100% JVM 单测）。
 *
 * 设计目标：让大模型准确知道「谁是谁」——
 * 1. 只有档案中显式登记过的关系才成立，其余人一律按陌生人处理，绝不臆造亲属关系；
 * 2. 关系登记支持一对多（爸爸可同时登记 妻子=妈妈、儿子=小明…）；
 * 3. 自动生成反向关系（妈妈档案里登记了「丈夫=爸爸」，则爸爸说话时也能推出「你是妈妈的丈夫」），
 *    避免用户只在一侧填写导致另一侧对话时 AI 不知情；
 * 4. 身份字段（姓名/生日/性别）单独成行，AI 答「我女儿几岁」「爸爸叫什么」时有据可依。
 */
object PersonGraph {

    /** 反向关系映射：正向写了「丈夫/妻子」，反向就是「妻子/丈夫」；父子母子互逆 */
    private val REVERSE = listOf(
        "丈夫" to "妻子", "妻子" to "丈夫",
        "爸爸" to "儿子/女儿", "爸爸" to "孩子", "父亲" to "孩子",
        "妈妈" to "儿子/女儿", "妈妈" to "孩子", "母亲" to "孩子",
        "儿子" to "爸爸/妈妈", "女儿" to "爸爸/妈妈", "孩子" to "爸爸/妈妈",
        "爷爷" to "孙子/孙女", "奶奶" to "孙子/孙女",
        "外公" to "外孙/外孙女", "外婆" to "外孙/外孙女",
        "哥哥" to "弟弟/妹妹", "弟弟" to "哥哥/姐姐",
        "姐姐" to "弟弟/妹妹", "妹妹" to "哥哥/姐姐",
        "老板" to "员工", "员工" to "老板",
        "老师" to "学生", "学生" to "老师",
        "朋友" to "朋友", "邻居" to "邻居", "同事" to "同事",
    )

    /** 找不到显式反向词时的兜底：直接说「X 是 Y 的〈关系〉」 */
    private fun reverseOf(relation: String): String {
        val clean = relation.trim()
        REVERSE.firstOrNull { it.first == clean || clean in it.first.split('/') }
            ?.let { return if (it.first == clean) it.second else it.first }
        return "对方（$clean）"
    }

    data class RelationLine(
        val target: String,
        val relation: String,
        val note: String = "",
        val derived: Boolean = false,
    )

    /**
     * 把某人的关系连同「别人档案里指向他」的反向关系汇总，去重后返回。
     * 例：爸爸登记「妻子=妈妈」，则查妈妈时会得到「丈夫=爸爸（反向推断）」。
     */
    fun relationsFor(name: String, profiles: List<VoiceprintProfile>): List<RelationLine> {
        val target = name.trim()
        if (target.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, RelationLine>()
        // 1. 自己档案里显式登记的关系（权威）
        profiles.firstOrNull { it.name.equals(target, ignoreCase = true) }
            ?.relations?.forEach { r ->
                val n = r.name.trim()
                if (n.isNotEmpty() && !n.equals(target, ignoreCase = true)) {
                    out[n.lowercase()] = RelationLine(n, r.relation.trim(), r.note.trim())
                }
            }
        // 2. 别人档案里指向自己的关系，反向推断补全（标 derived，冲突时以显式为准）
        profiles.forEach { p ->
            if (p.name.equals(target, ignoreCase = true)) return@forEach
            p.relations.forEach { r ->
                if (r.name.trim().equals(target, ignoreCase = true)) {
                    val rev = reverseOf(r.relation)
                    val key = p.name.trim().lowercase()
                    if (key.isNotEmpty() && !out.containsKey(key)) {
                        out[key] = RelationLine(p.name.trim(), rev, r.note.trim(), derived = true)
                    }
                }
            }
        }
        return out.values.toList()
    }

    /** 完整的「人物档案 + 关系」提示块；无人建档时返回空串 */
    fun buildBlock(profiles: List<VoiceprintProfile>): String {
        val valid = profiles.filter { it.name.isNotBlank() }
        if (valid.isEmpty()) return ""
        return buildString {
            appendLine("【本机人物档案与关系】（端侧声纹档案，严格遵守；档案之外的人一律视为陌生人，不要臆造亲属或熟人关系）")
            valid.forEach { p ->
                val who = p.identityLabel()
                val idParts = buildList {
                    if (p.realName.isNotBlank() && p.realName != p.name) add("姓名 ${p.realName}")
                    if (p.birthDate.isNotBlank()) add("出生 ${p.birthDate}")
                    if (p.gender.isNotBlank()) add("性别 ${p.gender}")
                }
                append("- $who")
                if (idParts.isNotEmpty()) append("（${idParts.joinToString("、")}）")
                appendLine("：")
                if (p.personaNote.isNotBlank()) appendLine("  · 特征偏好：${p.personaNote}")
                val rels = relationsFor(p.name, valid)
                if (rels.isEmpty()) {
                    appendLine("  · 未登记任何关系（其他人按陌生人对待）")
                } else {
                    rels.forEach { r ->
                        val suffix = buildString {
                            if (r.note.isNotBlank()) append("，${r.note}")
                            if (r.derived) append("（由对方档案反向推断）")
                        }
                        appendLine("  · ${who} 的${r.relation}是 ${r.target}$suffix")
                    }
                }
            }
            append("交互指引：称呼与关系只能依据上面的档案；被问到「我是谁/他是谁/我们什么关系」时按档案回答，" +
                "档案里没有的人就说不认识，不要猜。"
                + if (valid.size == 1) " 目前只登记了一位成员，其他未登记的人都是陌生人。" else "")
        }.trim()
    }
}

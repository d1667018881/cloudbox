package com.cloudbox.app.common

import java.text.Collator
import java.util.Locale

/**
 * 文件/文件夹名比较器：**数字自然序 + 中文拼音序 + 稳定兜底**。
 *
 * ## 为什么不直接用 [Collator]
 *
 * 之前 `SortMode.NAME_ASC` 与 `DownloadSortMode.NAME_ASC` 都是
 * `Collator.getInstance(Locale.CHINA).compare(a, b)`，有两个缺陷：
 * 1. **没有数字自然序**：Collator 逐字符比较，`第10个` 会排在 `第2个` 前面
 *    （字符 '1' < '2'），用户看到的是"越编越乱"。
 * 2. **没有 tie-break**：`strength = SECONDARY` 下 `A.txt` 与 `a.txt` 比较结果为 0，
 *    排序结果取决于底层排序稳定性，同一份列表两次排序顺序可能不同。
 *
 * ## 现在的规则（依次比较，命中的先返回）
 *
 * 1. 扫描两条名字，切出**数字段**与**非数字段**交替比较；
 * 2. 两个数字段 → 按数值比（去前导零后先比长度、再字典序；数值相等时短的在前，
 *    保证 `1` < `01` 的稳定顺序）；
 * 3. 两个非数字段 → 用 [Collator]（`strength = PRIMARY`）比，保留中文拼音序；
 * 4. 整串比完还剩字符 → 长的在后；
 * 5. 完全相同 → `compareTo` 兜底（区分大小写，避免"相等但不同名"的抖动）。
 *
 * [Collator] 不是线程安全的，这里用 [ThreadLocal] 每个线程一份实例；
 * 排序发生在 ViewModel 的展示层（主线程为主），开销可忽略。
 */
object NameOrder : Comparator<String> {

    private val collator: ThreadLocal<Collator> = ThreadLocal.withInitial {
        Collator.getInstance(Locale.CHINA).apply { strength = Collator.PRIMARY }
    }

    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val digitA = a[i].isDigit()
            val digitB = b[j].isDigit()
            val startA = i
            val startB = j
            if (digitA && digitB) {
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val c = compareNumeric(a.substring(startA, i), b.substring(startB, j))
                if (c != 0) return c
            } else {
                while (i < a.length && !a[i].isDigit()) i++
                while (j < b.length && !b[j].isDigit()) j++
                val c = collator.get()!!.compare(a.substring(startA, i), b.substring(startB, j))
                if (c != 0) return c
            }
        }
        if (i < a.length) return 1
        if (j < b.length) return -1
        return a.compareTo(b)
    }

    /** 纯数字段按数值比较：先比有效位数，再比字典序；数值相同则短（少前导零）在前 */
    private fun compareNumeric(x: String, y: String): Int {
        val tx = x.trimStart('0')
        val ty = y.trimStart('0')
        if (tx.length != ty.length) return tx.length - ty.length
        val c = tx.compareTo(ty)
        if (c != 0) return c
        return x.length - y.length
    }
}

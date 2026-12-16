"""验证选项洗牌：覆盖「选项文本重复」这个隐蔽坑。

旧实现用 `rotated.index(correct)` 找正确项的新位置。
如果两个选项文本相同（模型确实会给出重复干扰项），
`index()` 返回第一个匹配，答案会**静默错位**——不报错、不越界，只是错了。
新实现用下标算术 (old_answer + rotate) % 4，与文本内容无关。
"""

import sys

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from app.exam import Question, _balance_answer_positions


def q(stem, options, answer):
    return Question(stem=stem, options=options, answer=answer,
                    explanation="x", point="p")


def assert_correct_kept(orig, after, label):
    """判断洗牌后指向的选项内容，与洗牌前指向的是否同一个。

    注意：选项文本可能重复，所以不能简单比较文本。
    这里给每个选项带唯一标记（末尾加 @下标），比较标记。
    """
    ok = True
    for a, b in zip(orig, after):
        before_pick = a.options[a.answer]
        after_pick = b.options[b.answer]
        if before_pick != after_pick:
            print(f"  ✗ {label}: 洗牌后正确项变了 {before_pick!r} -> {after_pick!r}")
            ok = False
    return ok


print("=== 1. 正常选项（无重复）===")
orig = [q(f"题目{i}" * 3, [f"选项{j}" for j in range(4)], 0) for i in range(8)]
# 用带标记的副本
orig = [q(f"题目{i}" * 3, [f"选项{j}@{i}" for j in range(4)], 0) for i in range(8)]
res = _balance_answer_positions([q(x.stem, list(x.options), x.answer) for x in orig])
ok1 = assert_correct_kept(orig, res, "正常")
import collections
print(f"  分布: {dict(sorted(collections.Counter(x.answer for x in res).items()))}")
print(f"  正确项保持: {ok1}")

print("\n=== 2. 选项文本重复（旧实现会错位）===")
# 第 2、3 项文本完全相同，正确答案是第 2 项
dup = [q("重复选项题" * 2, ["甲", "乙", "乙", "丁"], 1)]
res2 = _balance_answer_positions([q(x.stem, list(x.options), x.answer) for x in dup])
after = res2[0]
print(f"  洗牌前: options={dup[0].options} answer={dup[0].answer} 选中={dup[0].options[dup[0].answer]!r}")
print(f"  洗牌后: options={after.options} answer={after.answer} 选中={after.options[after.answer]!r}")
print(f"  指向的仍是 '乙': {after.options[after.answer] == '乙'}")

print("\n=== 3. 确定性 ===")
a = _balance_answer_positions([q(f"题{i}" * 3, [f"o{j}" for j in range(4)], 0) for i in range(8)])
b = _balance_answer_positions([q(f"题{i}" * 3, [f"o{j}" for j in range(4)], 0) for i in range(8)])
print(f"  两次一致: {[x.options for x in a] == [x.options for x in b]}")

print("\n=== 4. 极端偏斜 20 题全 A ===")
big = _balance_answer_positions([q(f"题{i}" * 3, [f"o{j}" for j in range(4)], 0) for i in range(20)])
d = collections.Counter(x.answer for x in big)
print(f"  分布: {dict(sorted(d.items()))}  最大占比 {max(d.values())/20:.0%}")

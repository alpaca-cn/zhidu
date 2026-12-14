# Embedding 方案定稿（2026-12-14 实测）

> 结论先行：**用阿里云百炼 `text-embedding-v4` 做主路，本地 Ollama 做降级。**
> 两者都是 1024 维，配置里换个 `base_url` + `model` 即可切换。

---

## 一、为什么会有这个变更

原计划用本地 Ollama `qwen3-embedding:0.6b` 做唯一方案，理由是"不依赖网络、演示稳"。

但杨斌指出：**embedding 向量模型可以去百炼找**，并且手上有可用的百炼 Key（PaiSmart `.env` 里那个）。
实测后确认可用，于是重新评估。

---

## 二、实测数据

### 2.1 接口可用性

| 方案 | endpoint | 状态 | 维度 | 单条耗时 |
|---|---|---|---|---|
| **百炼 `text-embedding-v4`** | `https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings` | ✅ HTTP 200 | **1024** | 605ms/10条 = **60ms/条** |
| 本地 Ollama `qwen3-embedding:0.6b` | `http://127.0.0.1:11434/v1/embeddings` | ✅ HTTP 200 | **1024** | 82ms/条（预热后） |

两者都是 **OpenAI 兼容格式**（`data[].embedding`），代码层可以完全互换。

### 2.2 检索质量对比（真实课件片段，7 条查询）

用《操作系统》第 3 章的真实内容做 5 条文档、7 条查询：

| 查询 | 类型 | 本地 Ollama | 百炼 v4 | 胜 |
|---|---|---|---|---|
| 死锁的四个必要条件 | 关键词 | 0.881 | **0.916** | 百炼 |
| 银行家算法 | 关键词 | 0.854 | **0.855** | 百炼 |
| 怎么避免死锁 | 口语化 | 0.723 | **0.734** | 百炼 |
| 两个进程互相等着对方放资源 | 口语化 | 0.603 | 0.603 | 平 |
| 系统卡住不动了怎么查 | 同义表述 | 0.465 | **0.474** | 百炼 |
| 时间片轮转是什么 | 概念型 | **0.576** | 0.574 | 本地 |
| 地址怎么换算成物理位置 | 跨表述 | 0.488 | **0.522** | 百炼 |

**top-1 命中率：两者都是 5/7 = 71%**，百炼在 6/7 条的相似度分数上略高。

### 2.3 这个数据说明了什么（重要）

**两者质量基本持平**，百炼略优但差距很小。所以选百炼**不是因为质量**，而是：

| 理由 | 说明 |
|---|---|
| **不占本地内存** | 4GB 服务器上，Ollama 常驻要吃 700–900MB。用百炼可以完全不装 Ollama |
| **批量更快** | 60ms/条 vs 82ms/条，索引 500 块省约 11 秒 |
| **索引可离线预生成后导入** | 线上只做查询侧向量化，一次 60ms 完全可接受 |

**但必须保留本地 Ollama 作为一键降级**，因为：

| 风险 | 后果 |
|---|---|
| 百炼 Key 余额耗尽 / 到期 | 向量化全断 |
| 演示现场断网 | 向量化全断 |

所以检索层必须做成**可切换**的，`application.yml` 里一个开关。

---

## 三、测试中暴露的真问题（比选型更重要）

### 两条口语化查询，两个模型都答错了

```
「怎么避免死锁」→ 命中 doc4（检测与解除），期望 doc2（银行家算法）
「两个进程互相等着对方放资源」→ 命中 doc4，期望 doc1（四个必要条件）
```

**这不是模型不行，是文档粒度太粗。** doc2 的「银行家算法是一种避免死锁的算法」这句话里虽然有"避免死锁"四个字，
但 doc4 的「死锁的检测与解除」整体语义更靠近"怎么处理"。

### 这条对开发的直接要求

**切片策略必须调整**：

1. **切片长度从 512 字降到 300–400 字**——课件 PPT 一页本来就只有 100–200 字，
   512 字会把相邻页的内容混在一起，稀释语义
2. **保留页码元数据**，引用才能精确到"第 93 页"
3. **混合检索必须做**——这类边界 case 靠 BM25 关键词能捞回来（"避免死锁"四个字 doc2 里有）

> **这正是 D0 那份 ngram 测试（`D0-环境验证记录.md` §1）要说明的事**：
> BM25 和向量各有盲区，必须 RRF 融合。

---

## 四、定稿配置

### 4.1 主路：百炼

```yaml
embedding:
  provider: bailian          # bailian | ollama
  base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
  model: text-embedding-v4
  dimension: 1024
  batch-size: 10             # 百炼单次上限
  api-key: ${EMBEDDING_API_KEY}
```

### 4.2 降级：本地 Ollama

```yaml
embedding:
  provider: ollama
  base-url: http://127.0.0.1:11434/v1
  model: qwen3-embedding:0.6b
  dimension: 1024
  batch-size: 32
```

**关键**：两者维度相同（1024），所以**索引不需要重建就能切换**。
这是选 `text-embedding-v4` 而不是 `v3`（2048 维）的原因之一。

### 4.3 切换逻辑

```java
// EmbeddingClient 接口
public interface EmbeddingClient {
    List<float[]> embed(List<String> texts);
    int dimension();
    String providerName();
}

// 两个实现，@ConditionalOnProperty 按配置装配
BailianEmbeddingClient   // @ConditionalOnProperty(name="embedding.provider", havingValue="bailian", matchIfMissing=true)
OllamaEmbeddingClient    // @ConditionalOnProperty(name="embedding.provider", havingValue="ollama")
```

失败自动降级：

```java
public List<float[]> embed(List<String> texts) {
    try {
        return primary.embed(texts);
    } catch (Exception e) {
        log.warn("主 embedding 失败，降级到本地: {}", e.getMessage());
        return fallback.embed(texts);
    }
}
```

---

## 五、对项目其它部分的影响

| 项 | 影响 |
|---|---|
| `chunks.vector` BLOB 大小 | **4096 字节**（1024 × 4 float），已按此建表 |
| ES / MySQL 索引 | 无需改，本来就不用 ES |
| 线上部署内存 | **可以不装 Ollama**，省 700–900MB，2C4G 更宽裕 |
| 演示前准备 | 索引在本地生成后导出 SQL 导入线上，线上不需要跑 embedding |
| 作品说明 | 写清"向量化使用阿里云百炼 text-embedding-v4，本地 Ollama 作为降级方案" |

---

## 六、待确认（D1）

- [ ] 百炼 `text-embedding-v4` 的**免费额度**还剩多少（在百炼控制台看用量）
- [ ] 单次批量上限（文档说 10，实测 10 条 OK；试一下 25 条）
- [ ] 百炼 Key 是否是团队账号、比赛期间会不会过期

> 这几条不影响开发，但影响"能不能撑到 12-20 演示"。
> 杨斌在百炼控制台确认一下用量即可。

---

*版本 v1 · 2026-12-14 · 基于实测：百炼 v4 为主路，本地 Ollama 为降级，两者均 1024 维可互换*

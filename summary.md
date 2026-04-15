## 向量数据库存储操作入口总结

### 操作总结表

| 操作类型 | 完整接口路径 | Service 方法 | VectorStoreService 调用 |
|---------|-------------|-------------|------------------------|
| 创建知识库 | `POST /knowledge-base` | `KnowledgeBaseService.create()` | `vectorStoreAdmin.ensureVectorSpace()` |
| 新增 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks` | `KnowledgeChunkService.create()` | `indexDocumentChunks()` |
| 更新 Chunk | `PUT /knowledge-base/docs/{doc-id}/chunks/{chunk-id}` | `KnowledgeChunkService.update()` | `updateChunk()` |
| 删除 Chunk | `DELETE /knowledge-base/docs/{doc-id}/chunks/{chunk-id}` | `KnowledgeChunkService.delete()` | `deleteChunkById()` |
| 启用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/{chunk-id}/enable` | `KnowledgeChunkService.enableChunk()` | `indexDocumentChunks()` |
| 禁用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/{chunk-id}/disable` | `KnowledgeChunkService.disableChunk()` | `deleteChunkById()` |
| 批量启用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/batch-enable` | `KnowledgeChunkService.batchEnable()` | `indexDocumentChunks()` (循环) |
| 批量禁用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/batch-disable` | `KnowledgeChunkService.batchDisable()` | `deleteChunkById()` (循环) |
| 重建文档向量 | `POST /knowledge-base/docs/{doc-id}/chunks/rebuild` | `KnowledgeChunkService.rebuildByDocId()` | `deleteDocumentVectors()` + `indexDocumentChunks()` |
| 上传/更新文档 | `POST /knowledge-base/docs` | `KnowledgeDocumentService.upload()` | `deleteDocumentVectors()` + 异步 `indexDocumentChunks()` |
| 删除文档 | `DELETE /knowledge-base/docs/{doc-id}` | `KnowledgeDocumentService.delete()` | `deleteDocumentVectors()` |
| 查询 Chunk 列表 | `GET /knowledge-base/docs/{doc-id}/chunks` | `KnowledgeChunkService.pageQuery()` | 无 (仅查询 MySQL) |
| 查询文档列表 | `GET /knowledge-base/docs` | `KnowledgeDocumentService.pageQueryByKbId()` | 无 (仅查询 MySQL) |
| 查询知识库详情 | `GET /knowledge-base/{kb-id}` | `KnowledgeBaseService.queryById()` | 无 (仅查询 MySQL) |
| 删除知识库 | `DELETE /knowledge-base/{kb-id}` | `KnowledgeBaseService.delete()` | 无 (仅逻辑删除 MySQL，Collection 保留) |
| 重命名知识库 | `PUT /knowledge-base/{kb-id}` | `KnowledgeBaseService.rename()` | 无 (仅更新 MySQL) |
| 查询知识库列表 | `GET /knowledge-base` | `KnowledgeBaseService.pageQuery()` | 无 (仅查询 MySQL) |
| 流水线摄入 | `POST /ingestion/tasks` (Ingestion Pipeline) | `IndexerNode.execute()` | `milvusClient.insert()` (直接调用) |

---

### 详细操作说明

#### 1. 知识库管理

| 操作 | 接口路径 | 说明 |
|-----|---------|------|
| 创建知识库 | `POST /knowledge-base` | 创建 MySQL 记录 + RestFS 存储桶 + Milvus Collection |
| 查询知识库详情 | `GET /knowledge-base/{kb-id}` | 查询知识库详细信息 |
| 查询知识库列表 | `GET /knowledge-base` | 分页查询知识库列表 |
| 重命名知识库 | `PUT /knowledge-base/{kb-id}` | 仅更新 MySQL 名称字段 |
| 删除知识库 | `DELETE /knowledge-base/{kb-id}` | 仅逻辑删除 MySQL 记录，Milvus Collection 保留 |

#### 2. 文档管理

| 操作 | 接口路径 | 说明 |
|-----|---------|------|
| 上传/更新文档 | `POST /knowledge-base/docs` | 上传文档并异步分块，分块完成后自动索引向量 |
| 查询文档列表 | `GET /knowledge-base/docs/kb/{kb-id}` | 分页查询指定知识库下的文档列表 |
| 删除文档 | `DELETE /knowledge-base/docs/{doc-id}` | 删除 MySQL 记录 + Milvus 向量 |

#### 3. Chunk 管理

| 操作 | 接口路径 | 说明 |
|-----|---------|------|
| 查询 Chunk 列表 | `GET /knowledge-base/docs/{doc-id}/chunks` | 分页查询文档分片列表 |
| 新增 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks` | 创建 MySQL 记录 + Milvus 向量索引 |
| 更新 Chunk | `PUT /knowledge-base/docs/{doc-id}/chunks/{chunk-id}` | 更新 MySQL 记录 + Milvus 向量 |
| 删除 Chunk | `DELETE /knowledge-base/docs/{doc-id}/chunks/{chunk-id}` | 删除 MySQL 记录 + Milvus 向量 |
| 启用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/{chunk-id}/enable` | 更新 enabled=1 + Milvus 新增向量 |
| 禁用 Chunk | `POST /knowledge-base/docs/{doc-id}/chunks/{chunk-id}/disable` | 更新 enabled=0 + Milvus 删除向量 |
| 批量启用 | `POST /knowledge-base/docs/{doc-id}/chunks/batch-enable` | 批量更新 enabled=1 + Milvus 新增向量 |
| 批量禁用 | `POST /knowledge-base/docs/{doc-id}/chunks/batch-disable` | 批量更新 enabled=0 + Milvus 删除向量 |
| 重建向量索引 | `POST /knowledge-base/docs/{doc-id}/chunks/rebuild` | 先删除 Milvus 所有向量，再重新索引 enabled=1 的 chunks |

#### 4. 数据摄入流水线

| 操作 | 接口路径 | 说明 |
|-----|---------|------|
| 创建流水线 | `POST /ingestion/pipelines` | 创建数据处理流水线配置 |
| 执行任务 | `POST /ingestion/tasks` | 执行数据摄入任务，自动完成分块和向量索引 |
| 查询任务 | `GET /ingestion/tasks/{task-id}` | 查询任务执行状态和结果 |

---

### 核心接口实现类

- **VectorStoreService**: [`MilvusVectorStoreService`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/vector/MilvusVectorStoreService.java)
- **VectorStoreAdmin**: [`MilvusVectorStoreAdmin`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/core/vector/MilvusVectorStoreAdmin.java)
- **KnowledgeBaseService**: [`KnowledgeBaseServiceImpl`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeBaseServiceImpl.java)
- **KnowledgeDocumentService**: [`KnowledgeDocumentServiceImpl`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeDocumentServiceImpl.java)
- **KnowledgeChunkService**: [`KnowledgeChunkServiceImpl`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/knowledge/service/impl/KnowledgeChunkServiceImpl.java)
- **IndexerNode**: [`IndexerNode`](file:///Users/jaden/code/ragent/bootstrap/src/main/java/com/nageoffer/ai/ragent/ingestion/node/IndexerNode.java)


Milvus 创建


// ========== 步骤 2: 定义 Collection Schema ==========
// 创建字段列表（FieldSchema）
List<CreateCollectionReq.FieldSchema> fieldSchemaList = new ArrayList<>();

        // 字段 1: doc_id（主键）
        fieldSchemaList.add(
                CreateCollectionReq.FieldSchema.builder()
                        .name("doc_id")                    // 字段名
                        .dataType(DataType.VarChar)        // 数据类型：可变长字符串
                        .maxLength(36)                     // 最大长度（UUID 长度）
                        .isPrimaryKey(true)                // 主键标识
                        .autoID(false)                     // 非自增（由应用层生成）
                        .build()
        );

        // 字段 2: content（文本内容）
        fieldSchemaList.add(
                CreateCollectionReq.FieldSchema.builder()
                        .name("content")                   // 字段名
                        .dataType(DataType.VarChar)        // 数据类型：可变长字符串
                        .maxLength(65535)                  // 最大长度（64KB）
                        .build()
        );

        // 字段 3: metadata（元数据）
        fieldSchemaList.add(
                CreateCollectionReq.FieldSchema.builder()
                        .name("metadata")                  // 字段名
                        .dataType(DataType.JSON)           // 数据类型：JSON 对象
                        .build()
        );

        // 字段 4: embedding（向量数据）
        fieldSchemaList.add(
                CreateCollectionReq.FieldSchema.builder()
                        .name("embedding")                 // 字段名
                        .dataType(DataType.FloatVector)    // 数据类型：浮点向量
                        .dimension(ragDefaultProperties.getDimension())  // 维度：4096
                        .build()
        );

        // 构建 Collection Schema
        CreateCollectionReq.CollectionSchema collectionSchema = CreateCollectionReq.CollectionSchema
                .builder()
                .fieldSchemaList(fieldSchemaList)
                .build();

        // ========== 步骤 3: 配置向量索引 ==========
        // HNSW 索引参数（影响检索性能和精度）
        IndexParam hnswIndex = IndexParam.builder()
                .fieldName("embedding")                    // 索引字段
                .indexType(IndexParam.IndexType.HNSW)      // 索引类型：HNSW 分层导航小世界，默认首选 100万级数据性能最好，千万级以上考虑IVF系列
                .metricType(IndexParam.MetricType.COSINE)  // 相似度度量：余弦
                .indexName("embedding")                    // 索引名称
                .extraParams(Map.of(
                        "M", "48",                         // 最大连接数（越大精度越高，速度越慢）  每层
                        "efConstruction", "200",           // 构建时的搜索范围（越大构建越慢）
                        "mmap.enabled", "false"            // 禁用内存映射（使用磁盘）
                ))
                .build();

        // ========== 步骤 4: 创建 Collection ==========
        // 构建创建请求
        CreateCollectionReq createReq = CreateCollectionReq.builder()
                .collectionName(logicalName)               // Collection 名称
                .collectionSchema(collectionSchema)        // Schema 定义
                .primaryFieldName("doc_id")                // 主键字段
                .vectorFieldName("embedding")              // 向量字段
                .metricType(ragDefaultProperties.getMetricType())  // 相似度度量：COSINE
                .consistencyLevel(ConsistencyLevel.BOUNDED)       // 一致性级别：有界一致性
                .indexParams(List.of(hnswIndex))           // 索引参数列表
                .description(spec.getRemark())             // 描述信息
                .build();

        // 调用 Milvus SDK 创建 Collection
        // 这是一个同步操作，会阻塞直到创建完成
        milvusClient.createCollection(createReq);


一、Milvus 最常用的 5 种向量索引类型（优先级排序）
向量索引的核心作用：牺牲极小精度，换取检索速度指数级提升
表格
索引类型	全称	核心特点	适用场景	支持度量类型
HNSW（你在用）	分层导航小世界	🔥 工业级首选
精度最高、速度最快、内存占用中等
支持高并发低延迟	生产环境、高并发、100 万 + 向量、RAG / 推荐 / 检索	COSINE/L2/IP
FLAT	暴力检索	精度 100%，全量遍历
速度极慢，无压缩	向量数 < 1 万、测试环境、需要绝对精准	全部
IVF_FLAT	倒排索引 + 暴力检索	精度高，速度中等
平衡性能和精准度	10 万～1000 万向量、中等并发	COSINE/L2/IP
IVF_SQ8	倒排索引 + 8 位标量量化	向量压缩 75%，内存占用极低
精度轻微下降，速度快	内存紧张、百万级向量、低成本部署	COSINE/L2/IP
IVF_PQ	倒排索引 + 乘积量化	极致压缩（1/16 内存）
精度损失较大，速度最快	超大规模（亿级）、极致内存优化	COSINE/L2/IP



1. HNSW 核心构建参数（建索引时设置，不可修改）
   表格
   参数名	取值	含义	生产推荐值
   M	4~64	每层节点的最大邻居连接数
   越大：精度越高、内存占用越高、速度越慢	16 / 32 / 48（你用的）
   efConstruction	128~512	构建索引时的搜索范围
   越大：索引构建越慢、精度越高	200 / 256
   mmap.enabled	true/false	是否启用磁盘内存映射
   true = 省内存、速度慢；false = 全加载内存、速度快	false（高性能）
2. HNSW 搜索参数（查询时设置，动态调整）
   ⚠️ 这个不在建索引时配置，在搜索时设置
   表格
   参数名	含义	推荐值
   ef	搜索时的邻居列表大小
   越大：精度越高，速度越慢	64~256


四、IVF 系列索引 extraParams（备用方案）
如果你的向量量极大 / 内存极小，会用到 IVF，核心参数：
1. 通用 IVF 参数
   表格
   参数名	含义	推荐值
   nlist	聚类中心数量（分桶数）
   公式：nlist = 根号 (向量总数)	1024 / 2048 / 4096
   nprobe	搜索时查询的桶数量
   越大：精度越高，速度越慢	32 / 64 / 128
2. IVF_PQ 专用（极致压缩）
   表格
   参数名	含义	推荐值
   m	向量分段数，必须能被维度整除	向量维度 / 4
   nbits	量化位数	8


Milvus 一致性级别全解析（含你用的 BOUNDED）
Milvus 支持 4 种一致性级别（从强到弱排序），核心是通过 GuaranteeTs（保证时间戳） 机制控制读写可见性，平衡数据一致性与查询性能Milvus。你代码中用的 Bounded（有界一致性） 是 Milvus 默认值，兼顾性能与可控一致性窗口Milvus。
一、四种一致性级别总览（从强到弱）
表格
级别	英文	核心语义	延迟	适用场景
强一致性	Strong	读取绝对最新数据，写入后全局立即可见	最高	金融交易、支付系统、需要绝对精准的场景 Milvus
有界一致性	Bounded	允许短暂窗口（默认 5 秒）内读旧数据，超时后全局一致	中	推荐系统、RAG、大多数生产场景（默认） Milvus
会话一致性	Session	同一客户端会话内，写入立即对自己可见，跨会话可能延迟	中低	单用户操作、个人知识库、需要即时反馈的场景 Milvus
最终一致性	Eventually	不保证读最新，所有副本最终会收敛一致	最低	日志分析、批量数据处理、对实时性无要求的场景 Milvus

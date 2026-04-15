/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.core.vector;

import com.nageoffer.ai.ragent.rag.config.RAGDefaultProperties;
import com.nageoffer.ai.ragent.framework.exception.kb.VectorCollectionAlreadyExistsException;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Milvus 向量空间管理实现类
 * 
 * 【职责】
 * - 管理 Milvus Collection 的创建和存在性检查
 * - 定义向量库的 Schema（字段结构）
 * - 配置向量索引参数（HNSW 索引）
 * 
 * 【依赖注入】
 * - MilvusClientV2: Milvus Java SDK v2 客户端
 * - RAGDefaultProperties: RAG 默认配置（维度、相似度类型等）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MilvusVectorStoreAdmin implements VectorStoreAdmin {

    private final MilvusClientV2 milvusClient;
    private final RAGDefaultProperties ragDefaultProperties;

    /**
     * 确保向量空间存在（不存在则创建）
     * 
     * 【幂等性】
     * - 如果 Collection 已存在，抛出 VectorCollectionAlreadyExistsException
     * - 调用方需要自行保证不会重复创建同名 Collection
     * 
     * 【Collection Schema】
     * 1. doc_id: VARCHAR(36) - 主键（文档/分块 ID）
     * 2. content: VARCHAR(65535) - 文本内容
     * 3. metadata: JSON - 元数据（kb_id, doc_id, chunk_index 等）
     * 4. embedding: FLOAT_VECTOR(4096) - 向量数据
     * 
     * 【索引配置】
     * - 索引类型：HNSW（Hierarchical Navigable Small World）
     * - 相似度度量：COSINE（余弦相似度）
     * - M: 48（最大连接数）
     * - efConstruction: 200（构建时的搜索范围）
     * - mmap.enabled: false（禁用内存映射）
     * 
     * @param spec 向量空间规格
     */
    @Override
    public void ensureVectorSpace(VectorSpaceSpec spec) {
        // 获取 Collection 名称（逻辑名称）
        String logicalName = spec.getSpaceId().getLogicalName();
        
        // ========== 步骤 1: 检查 Collection 是否存在 ==========
        // 调用 Milvus SDK 的 hasCollection 方法
        // 返回 Boolean 类型，需要使用 Boolean.TRUE.equals() 避免空指针
        boolean exists = Boolean.TRUE.equals(milvusClient.hasCollection(
                HasCollectionReq.builder().collectionName(logicalName).build()
        ));
        if (exists) {
            // 如果已存在，抛出异常（由调用方处理）
            throw new VectorCollectionAlreadyExistsException(logicalName);
        }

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
                .indexType(IndexParam.IndexType.HNSW)      // 索引类型：HNSW
                .metricType(IndexParam.MetricType.COSINE)  // 相似度度量：余弦
                .indexName("embedding")                    // 索引名称
                .extraParams(Map.of(
                        "M", "48",                         // 最大连接数（越大精度越高，速度越慢）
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
        
        log.info("成功创建 Milvus Collection, name={}, dimension={}, metricType={}",
                logicalName, ragDefaultProperties.getDimension(), ragDefaultProperties.getMetricType());
    }

    /**
     * 判断向量空间是否存在
     * 
     * @param spaceId 向量空间 ID
     * @return true-存在，false-不存在
     */
    @Override
    public boolean vectorSpaceExists(VectorSpaceId spaceId) {
        String logicalName = spaceId.getLogicalName();
        return milvusClient.hasCollection(
                HasCollectionReq.builder().collectionName(logicalName).build()
        );
    }
}

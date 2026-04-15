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

package com.nageoffer.ai.ragent.knowledge.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkBatchRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkCreateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkPageRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkUpdateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeChunkVO;
import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.framework.web.Results;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeChunkService;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 知识库 Chunk 管理接口
 */
@RestController
@RequiredArgsConstructor
@Validated
public class KnowledgeChunkController {

    private final KnowledgeChunkService knowledgeChunkService;

    /**
     * 查询 Chunk 列表接口
     * 
     * 【HTTP 协议】GET
     * 【完整路径】/api/ragent/knowledge-base/docs/{doc-id}/chunks
     * 【请求类型】application/json
     * 
     * 【核心功能】
     * 分页查询指定文档下的所有 Chunk（分块）信息
     * 
     * 【Chunk 概念】
     * Chunk 是文档的最小分块单元，每个 Chunk 包含：
     * - id: Chunk 唯一标识
     * - content: 分块后的文本内容
     * - index: 分块序号
     * - enabled: 是否启用（启用后才会在向量库中建立索引）
     * 
     * 【与 startChunk 的区别】
     * - startChunk: 触发分块任务（创建新的 Chunk）
     * - pageQuery: 查询已存在的 Chunk（不对向量库做任何操作）
     * 
     * 【请求参数】
     * - requestParam.current: 页码（默认 1）
     * - requestParam.size: 每页数量（默认 10）
     * 
     * 【返回结果】分页后的 Chunk 列表
     */
    @GetMapping("/knowledge-base/docs/{doc-id}/chunks")
    public Result<IPage<KnowledgeChunkVO>> pageQuery(@PathVariable("doc-id") String docId,
                                                     @Validated KnowledgeChunkPageRequest requestParam) {
        return Results.success(knowledgeChunkService.pageQuery(docId, requestParam));
    }

    /**
     * 新增 Chunk 接口
     * 
     * 【HTTP 协议】POST
     * 【完整路径】/api/ragent/knowledge-base/docs/{doc-id}/chunks
     * 【请求类型】application/json
     * 
     * 【核心功能】
     * 手动为文档添加单个 Chunk，并自动建立向量索引
     * 
     * 【使用场景】
     * - 文档自动分块后，发现某个重要段落被错误切割
     * - 需要手动补充额外的分块内容
     * - 手动干预分块结果
     * 
     * 【执行流程】
     * 1. 校验文档存在性
     * 2. 创建 Chunk 记录（MySQL）
     * 3. 生成向量（调用 Embedding 模型）
     * 4. 写入 Milvus 向量库
     * 
     * 【与 startChunk 的区别】
     * - startChunk: 对整个文档重新分块（删除旧分块，创建新分块）
     * - create: 在现有分块基础上新增单个分块
     * 
     * 【请求参数】
     * - request.content: 分块文本内容
     * - request.index: 分块序号（可选，默认追加到最后）
     * 
     * 【返回结果】创建的 Chunk 信息（包含 ID、内容、索引等）
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks")
    public Result<KnowledgeChunkVO> create(@PathVariable("doc-id") String docId,
                                           @RequestBody KnowledgeChunkCreateRequest request) {
        return Results.success(knowledgeChunkService.create(docId, request));
    }

    /**
     * 更新 Chunk 内容
     */
    @PutMapping("/knowledge-base/docs/{doc-id}/chunks/{chunk-id}")
    public Result<Void> update(@PathVariable("doc-id") String docId,
                               @PathVariable("chunk-id") String chunkId,
                               @RequestBody KnowledgeChunkUpdateRequest request) {
        knowledgeChunkService.update(docId, chunkId, request);
        return Results.success();
    }

    /**
     * 删除 Chunk
     */
    @DeleteMapping("/knowledge-base/docs/{doc-id}/chunks/{chunk-id}")
    public Result<Void> delete(@PathVariable("doc-id") String docId,
                               @PathVariable("chunk-id") String chunkId) {
        knowledgeChunkService.delete(docId, chunkId);
        return Results.success();
    }

    /**
     * 启用单条 Chunk
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks/{chunk-id}/enable")
    public Result<Void> enable(@PathVariable("doc-id") String docId,
                               @PathVariable("chunk-id") String chunkId) {
        knowledgeChunkService.enableChunk(docId, chunkId, true);
        return Results.success();
    }

    /**
     * 禁用单条 Chunk
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks/{chunk-id}/disable")
    public Result<Void> disable(@PathVariable("doc-id") String docId,
                                @PathVariable("chunk-id") String chunkId) {
        knowledgeChunkService.enableChunk(docId, chunkId, false);
        return Results.success();
    }

    /**
     * 批量启用 Chunk
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks/batch-enable")
    public Result<Void> batchEnable(@PathVariable("doc-id") String docId,
                                    @RequestBody(required = false) KnowledgeChunkBatchRequest request) {
        knowledgeChunkService.batchEnable(docId, request);
        return Results.success();
    }

    /**
     * 批量禁用 Chunk
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks/batch-disable")
    public Result<Void> batchDisable(@PathVariable("doc-id") String docId,
                                     @RequestBody(required = false) KnowledgeChunkBatchRequest request) {
        knowledgeChunkService.batchDisable(docId, request);
        return Results.success();
    }

    /**
     * 重建文档向量（以 MySQL enabled=1 的 chunk 为准）
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunks/rebuild")
    public Result<Void> rebuild(@PathVariable("doc-id") String docId) {
        knowledgeChunkService.rebuildByDocId(docId);
        return Results.success();
    }
}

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
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUploadRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeDocumentUpdateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentVO;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentChunkLogVO;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeDocumentSearchVO;
import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.framework.web.Results;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeDocumentService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 知识库文档管理控制器
 * 提供文档的上传、分块、删除、查询、启用/禁用等功能
 */
@RestController
@RequiredArgsConstructor
@Validated
public class KnowledgeDocumentController {

    private final KnowledgeDocumentService documentService;

    /**
     * 上传文档接口
     * 
     * 【HTTP 协议】POST
     * 【完整路径】/api/ragent/knowledge-base/{kb-id}/docs/upload
     * 【请求类型】multipart/form-data（支持文件上传）
     * 
     * 【核心功能】
     * 1. 文档元数据入库（MySQL）
     * 2. 原始文件存储（RestFS S3）
     * 3. 异步触发分块任务（不阻塞响应）
     * 
     * 【执行流程】
     * 1. 校验知识库存在性
     * 2. 创建/更新文档记录（MySQL）
     * 3. 上传文件到 RestFS 存储桶
     * 4. 异步提交分块任务（通过线程池）
     * 
     * 【注意】
     * - 此接口立即返回，分块任务异步执行
     * - 分块进度可通过 GET /knowledge-base/docs/{doc-id}/chunk 查询
     * - 支持覆盖更新：同名文档会删除旧记录后创建新记录
     * 
     * 【请求参数】
     * - file: MultipartFile（可选，支持 PDF、Word、Markdown 等）
     * - requestParam.name: 文档显示名称
     * - requestParam.chunkSize: 分块大小（默认 500 字符）
     * - requestParam.overwrite: 是否覆盖同名文档（默认 false）
     * 
     * 【返回结果】文档信息（包含文档 ID、分块状态等）
     */
    @PostMapping(value = "/knowledge-base/{kb-id}/docs/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KnowledgeDocumentVO> upload(@PathVariable("kb-id") String kbId,
                                              @RequestPart(value = "file", required = false) MultipartFile file,
                                              @ModelAttribute KnowledgeDocumentUploadRequest requestParam) {
        return Results.success(documentService.upload(kbId, requestParam, file));
    }

    /**
     * 开始分块接口
     * 
     * 【HTTP 协议】POST
     * 【完整路径】/api/ragent/knowledge-base/docs/{doc-id}/chunk
     * 【请求类型】application/json（无请求体）
     * 
     * 【核心功能】
     * 手动触发文档分块任务，将文档内容切分为多个 Chunk 并建立向量索引
     * 
     * 【执行流程】
     * 1. 从 RestFS 读取原始文档文件
     * 2. 文本抽取（PDF 解析、Word 解析等）
     * 3. 文本分块（按 chunkSize 切分）
     * 4. 向量化（调用 Embedding 模型生成向量）
     * 5. 写入 Milvus 向量库
     * 
     * 【适用场景】
     * - 上传文档后未自动分块（如上传时指定了不自动分块）
     * - 修改文档后需要重新分块
     * - 分块任务失败后重试
     * 
     * 【注意】
     * - 如果文档已有分块，此操作会先删除旧分块再创建新分块
     * - 异步执行，分块进度可通过 GET /knowledge-base/docs/{doc-id}/chunk 查询
     * - Chunk 状态：PENDING（待处理）→ PROCESSING（处理中）→ COMPLETED（完成）/ FAILED（失败）
     * 
     * 【返回结果】无（分块任务异步执行）
     */
    @PostMapping("/knowledge-base/docs/{doc-id}/chunk")
    public Result<Void> startChunk(@PathVariable(value = "doc-id") String docId) {
        documentService.startChunk(docId);
        return Results.success();
    }

    /**
     * 删除文档：逻辑删除。可选同时删除向量库中该文档的所有 chunk
     */
    @DeleteMapping("/knowledge-base/docs/{doc-id}")
    public Result<Void> delete(@PathVariable(value = "doc-id") String docId) {
        documentService.delete(docId);
        return Results.success();
    }

    /**
     * 查询文档详情
     */
    @GetMapping("/knowledge-base/docs/{docId}")
    public Result<KnowledgeDocumentVO> get(@PathVariable String docId) {
        return Results.success(documentService.get(docId));
    }

    /**
     * 更新文档信息
     */
    @PutMapping("/knowledge-base/docs/{docId}")
    public Result<Void> update(@PathVariable String docId,
                               @RequestBody KnowledgeDocumentUpdateRequest requestParam) {
        documentService.update(docId, requestParam);
        return Results.success();
    }

    /**
     * 分页查询文档列表（支持状态/关键字过滤）
     */
    @GetMapping("/knowledge-base/{kb-id}/docs")
    public Result<IPage<KnowledgeDocumentVO>> page(@PathVariable(value = "kb-id") String kbId,
                                                   @RequestParam(value = "pageNo", defaultValue = "1") int pageNo,
                                                   @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
                                                   @RequestParam(value = "status", required = false) String status,
                                                   @RequestParam(value = "keyword", required = false) String keyword) {
        return Results.success(documentService.page(kbId, new Page<>(pageNo, pageSize), status, keyword));
    }

    /**
     * 搜索文档（全局检索建议）
     */
    @GetMapping("/knowledge-base/docs/search")
    public Result<List<KnowledgeDocumentSearchVO>> search(@RequestParam(value = "keyword", required = false) String keyword,
                                                          @RequestParam(value = "limit", defaultValue = "8") int limit) {
        return Results.success(documentService.search(keyword, limit));
    }

    /**
     * 启用/禁用文档
     */
    @PatchMapping("/knowledge-base/docs/{docId}/enable")
    public Result<Void> enable(@PathVariable String docId,
                               @RequestParam("value") boolean enabled) {
        documentService.enable(docId, enabled);
        return Results.success();
    }

    /**
     * 查询文档分块日志列表
     */
    @GetMapping("/knowledge-base/docs/{docId}/chunk-logs")
    public Result<IPage<KnowledgeDocumentChunkLogVO>> getChunkLogs(@PathVariable String docId,
                                                                   @RequestParam(value = "pageNo", defaultValue = "1") int pageNo,
                                                                   @RequestParam(value = "pageSize", defaultValue = "10") int pageSize) {
        return Results.success(documentService.getChunkLogs(docId, new Page<>(pageNo, pageSize)));
    }
}

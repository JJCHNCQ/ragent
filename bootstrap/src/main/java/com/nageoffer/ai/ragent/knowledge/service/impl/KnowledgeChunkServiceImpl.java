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

package com.nageoffer.ai.ragent.knowledge.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkBatchRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkCreateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkPageRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeChunkUpdateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeChunkVO;
import com.nageoffer.ai.ragent.core.chunk.VectorChunk;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeChunkDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeChunkMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.infra.embedding.EmbeddingService;
import com.nageoffer.ai.ragent.infra.token.TokenCounterService;
import com.nageoffer.ai.ragent.rag.core.vector.VectorStoreService;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeChunkService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 知识库 Chunk 服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeChunkServiceImpl implements KnowledgeChunkService {

    private final KnowledgeChunkMapper chunkMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final EmbeddingService embeddingService;
    private final TokenCounterService tokenCounterService;
    private final VectorStoreService vectorStoreService;

    @Override
    public Boolean existsByDocId(String docId) {
        List<KnowledgeChunkDO> chunkDOList = chunkMapper.selectList(
                Wrappers.lambdaQuery(KnowledgeChunkDO.class).eq(KnowledgeChunkDO::getDocId, docId)
        );
        return chunkDOList != null && !chunkDOList.isEmpty();
    }

    /**
     * 查询 Chunk 列表接口（完整调用链路）
     * 
     * 【Controller 层】
     * - GET /knowledge-base/docs/{doc-id}/chunks
     * - KnowledgeChunkController.pageQuery()
     * 
     * 【Service 层】
     * - KnowledgeChunkServiceImpl.pageQuery()
     * 
     * 【执行流程】
     * 1. 【MySQL】校验文档存在性
     * 2. 【MySQL】分页查询 Chunk 列表
     * 3. 【MySQL】补充 token 计数（如果缺失）
     * 
     * 【涉及的中间件】
     * - MySQL: 存储 Chunk 元数据
     * 
     * 【注意】
     * - 此接口仅查询 MySQL，不涉及 Milvus 向量库
     * - Chunk 的 enabled 字段表示是否启用（启用后才参与向量检索）
     * - 返回结果按 chunkIndex 升序排列
     * 
     * @param docId 文档 ID
     * @param requestParam 分页请求参数
     * @return 分页后的 Chunk 列表
     */
    @Override
    public IPage<KnowledgeChunkVO> pageQuery(String docId, KnowledgeChunkPageRequest requestParam) {
        // ========== 步骤 1: MySQL - 校验文档存在性 ==========
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        // ========== 步骤 2: MySQL - 分页查询 Chunk ==========
        // 支持按 enabled 状态过滤
        LambdaQueryWrapper<KnowledgeChunkDO> queryWrapper = new LambdaQueryWrapper<KnowledgeChunkDO>()
                .eq(KnowledgeChunkDO::getDocId, docId)
                .eq(requestParam.getEnabled() != null, KnowledgeChunkDO::getEnabled, requestParam.getEnabled())
                .orderByAsc(KnowledgeChunkDO::getChunkIndex);  // 按分块序号升序排列

        Page<KnowledgeChunkDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<KnowledgeChunkDO> result = chunkMapper.selectPage(page, queryWrapper);
        
        // ========== 步骤 3: 补充 Token 计数 ==========
        // 如果 Token 计数缺失，自动计算并补充
        fillTokenCountsIfMissing(result.getRecords());
        
        return result.convert(each -> BeanUtil.toBean(each, KnowledgeChunkVO.class));
    }

    /**
     * 新增 Chunk 接口（完整调用链路）
     * 
     * 【Controller 层】
     * - POST /knowledge-base/docs/{doc-id}/chunks
     * - KnowledgeChunkController.create()
     * 
     * 【Service 层】
     * - KnowledgeChunkServiceImpl.create()
     * 
     * 【执行流程】
     * 1. 【MySQL】校验文档存在性
     * 2. 【MySQL】计算分块序号（自动追加到最后）
     * 3. 【MySQL】插入 Chunk 记录
     * 4. 【Embedding Service】生成向量
     * 5. 【Milvus】写入向量索引
     * 
     * 【涉及的中间件】
     * - MySQL: 存储 Chunk 元数据
     * - Embedding Service: 向量化模型（生成 4096 维向量）
     * - Milvus: 向量索引存储
     * 
     * 【与 startChunk 的区别】
     * - startChunk: 对整个文档重新分块（删除旧分块，创建新分块）
     * - create: 在现有分块基础上新增单个分块
     * 
     * 【注意事项】
     * - 新增的 Chunk 默认 enabled=1（启用）
     * - 自动计算 contentHash 用于去重
     * - 自动计算 charCount 和 tokenCount
     * 
     * @param docId 文档 ID
     * @param requestParam Chunk 创建请求参数
     * @return 创建的 Chunk 信息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeChunkVO create(String docId, KnowledgeChunkCreateRequest requestParam) {
        // ========== 步骤 1: MySQL - 校验文档存在性 ==========
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        // ========== 参数校验 ==========
        String content = requestParam.getContent();
        Assert.notBlank(content, () -> new ClientException("Chunk 内容不能为空"));

        // ========== 步骤 2: MySQL - 计算分块序号 ==========
        // 如果未指定 index，自动取当前最大值 + 1
        Integer chunkIndex = requestParam.getIndex();
        if (chunkIndex == null) {
            int maxIndex = chunkMapper.selectOne(
                    new LambdaQueryWrapper<KnowledgeChunkDO>()
                            .eq(KnowledgeChunkDO::getDocId, docId)
                            .orderByDesc(KnowledgeChunkDO::getChunkIndex)
                            .last("LIMIT 1")
            ) != null ? chunkMapper.selectOne(
                    new LambdaQueryWrapper<KnowledgeChunkDO>()
                            .eq(KnowledgeChunkDO::getDocId, docId)
                            .orderByDesc(KnowledgeChunkDO::getChunkIndex)
                            .last("LIMIT 1")
            ).getChunkIndex() : -1;
            chunkIndex = maxIndex + 1;
        }

        // ========== 计算元数据 ==========
        String contentHash = calculateHash(content);  // 内容哈希（用于去重）
        int charCount = content.length();             // 字符数
        String embeddingModel = resolveEmbeddingModel(documentDO.getKbId());  // 获取 Embedding 模型
        Integer tokenCount = resolveTokenCount(content);  // Token 数

        // ========== 步骤 3: MySQL - 插入 Chunk 记录 ==========
        KnowledgeChunkDO chunkDO = KnowledgeChunkDO.builder()
                .id(Long.parseLong(requestParam.getChunkId()))
                .kbId(documentDO.getKbId())
                .docId(Long.parseLong(docId))
                .chunkIndex(chunkIndex)
                .content(content)
                .contentHash(contentHash)
                .charCount(charCount)
                .tokenCount(tokenCount)
                .enabled(1)  // 默认启用
                .createdBy(UserContext.getUsername())
                .build();

        chunkMapper.insert(chunkDO);
        log.info("新增 Chunk 成功, kbId={}, docId={}, chunkId={}, chunkIndex={}", documentDO.getKbId(), docId, chunkDO.getId(), chunkIndex);

        // ========== 步骤 4: Milvus - 写入向量索引 ==========
        // 同步写入 Milvus（包含生成向量和写入索引）
        syncChunkToMilvus(String.valueOf(documentDO.getKbId()), docId, chunkDO, embeddingModel);

        return BeanUtil.toBean(chunkDO, KnowledgeChunkVO.class);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void batchCreate(String docId, List<KnowledgeChunkCreateRequest> requestParams) {
        batchCreate(docId, requestParams, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void batchCreate(String docId, List<KnowledgeChunkCreateRequest> requestParams, boolean writeVector) {
        if (CollUtil.isEmpty(requestParams)) {
            return;
        }

        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        boolean needAutoIndex = requestParams.stream().anyMatch(request -> request.getIndex() == null);
        int nextIndex = 0;
        if (needAutoIndex) {
            KnowledgeChunkDO latest = chunkMapper.selectOne(
                    new LambdaQueryWrapper<KnowledgeChunkDO>()
                            .eq(KnowledgeChunkDO::getDocId, docId)
                            .orderByDesc(KnowledgeChunkDO::getChunkIndex)
                            .last("LIMIT 1")
            );
            nextIndex = latest != null && latest.getChunkIndex() != null ? latest.getChunkIndex() + 1 : 0;
        }

        Long docIdLong = Long.parseLong(docId);
        Long kbId = documentDO.getKbId();
        String username = UserContext.getUsername();
        String embeddingModel = resolveEmbeddingModel(kbId);
        List<KnowledgeChunkDO> chunkDOList = new ArrayList<>(requestParams.size());

        for (KnowledgeChunkCreateRequest request : requestParams) {
            String content = request.getContent();
            Assert.notBlank(content, () -> new ClientException("Chunk 内容不能为空"));

            Integer chunkIndex = request.getIndex();
            if (chunkIndex == null) {
                chunkIndex = nextIndex++;
            }

            String chunkId = request.getChunkId();
            if (!StringUtils.hasText(chunkId)) {
                chunkId = IdUtil.getSnowflakeNextIdStr();
            }

            KnowledgeChunkDO chunkDO = KnowledgeChunkDO.builder()
                    .id(Long.parseLong(chunkId))
                    .kbId(kbId)
                    .docId(docIdLong)
                    .chunkIndex(chunkIndex)
                    .content(content)
                    .contentHash(calculateHash(content))
                    .charCount(content.length())
                    .tokenCount(resolveTokenCount(content))
                    .enabled(1)
                    .createdBy(username)
                    .build();
            chunkDOList.add(chunkDO);
        }

        // 批量写入数据库，向量索引由上层统一处理以避免重复计算
        chunkMapper.insert(chunkDOList);

        if (writeVector) {
            String kbIdStr = String.valueOf(documentDO.getKbId());
            List<VectorChunk> vectorChunks = chunkDOList.stream()
                    .map(each -> VectorChunk.builder()
                            .chunkId(String.valueOf(each.getId()))
                            .content(each.getContent())
                            .index(each.getChunkIndex())
                            .build())
                    .toList();
            if (CollUtil.isNotEmpty(vectorChunks)) {
                attachEmbeddings(vectorChunks, embeddingModel);
                vectorStoreService.indexDocumentChunks(kbIdStr, docId, vectorChunks);
            }
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void update(String docId, String chunkId, KnowledgeChunkUpdateRequest requestParam) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        KnowledgeChunkDO chunkDO = chunkMapper.selectById(chunkId);
        Assert.notNull(chunkDO, () -> new ClientException("Chunk 不存在"));
        Assert.isTrue(chunkDO.getDocId().equals(Long.parseLong(docId)), () -> new ClientException("Chunk 不属于该文档"));

        String newContent = requestParam.getContent();
        Assert.notBlank(newContent, () -> new ClientException("Chunk 内容不能为空"));

        if (newContent.equals(chunkDO.getContent())) {
            return;
        }

        chunkDO.setContent(newContent);
        chunkDO.setContentHash(calculateHash(newContent));
        chunkDO.setCharCount(newContent.length());
        String embeddingModel = resolveEmbeddingModel(documentDO.getKbId());
        chunkDO.setTokenCount(resolveTokenCount(newContent));
        chunkDO.setUpdatedBy(UserContext.getUsername());

        chunkMapper.updateById(chunkDO);

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("更新 Chunk 成功, kbId={}, docId={}, chunkId={}", kbId, docId, chunkId);

        // 同步向量数据库
        vectorStoreService.updateChunk(
                String.valueOf(chunkDO.getKbId()),
                docId,
                VectorChunk.builder()
                        .chunkId(chunkId)
                        .content(newContent)
                        .index(chunkDO.getChunkIndex())
                        .embedding(toArray(embedContent(newContent, embeddingModel)))
                        .build()
        );
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(String docId, String chunkId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        KnowledgeChunkDO chunkDO = chunkMapper.selectById(chunkId);
        Assert.notNull(chunkDO, () -> new ClientException("Chunk 不存在"));
        Assert.isTrue(chunkDO.getDocId().equals(Long.parseLong(docId)), () -> new ClientException("Chunk 不属于该文档"));

        chunkMapper.deleteById(chunkId);

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("删除 Chunk 成功, kbId={}, docId={}, chunkId={}", kbId, docId, chunkId);

        deleteChunkFromMilvus(kbId, chunkId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void enableChunk(String docId, String chunkId, boolean enabled) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        validateDocumentEnabledForChunkEnable(documentDO, enabled);

        KnowledgeChunkDO chunkDO = chunkMapper.selectById(chunkId);
        Assert.notNull(chunkDO, () -> new ClientException("Chunk 不存在"));
        Assert.isTrue(chunkDO.getDocId().equals(Long.parseLong(docId)), () -> new ClientException("Chunk 不属于该文档"));

        // 如果状态没变，直接返回
        int enabledValue = enabled ? 1 : 0;
        if (chunkDO.getEnabled().equals(enabledValue)) {
            return;
        }

        chunkDO.setEnabled(enabledValue);
        chunkDO.setUpdatedBy(UserContext.getUsername());
        chunkMapper.updateById(chunkDO);

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("{}Chunk 成功, kbId={}, docId={}, chunkId={}", enabled ? "启用" : "禁用", kbId, docId, chunkId);

        if (enabled) {
            syncChunkToMilvus(kbId, docId, chunkDO, resolveEmbeddingModel(documentDO.getKbId()));
        } else {
            deleteChunkFromMilvus(kbId, chunkId);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void batchEnable(String docId, KnowledgeChunkBatchRequest requestParam) {
        batchUpdateEnabled(docId, requestParam, true);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void batchDisable(String docId, KnowledgeChunkBatchRequest requestParam) {
        batchUpdateEnabled(docId, requestParam, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void rebuildByDocId(String docId) {
        doRebuildByDocId(docId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateEnabledByDocId(String docId, boolean enabled) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        int enabledValue = enabled ? 1 : 0;
        chunkMapper.update(
                Wrappers.lambdaUpdate(KnowledgeChunkDO.class)
                        .eq(KnowledgeChunkDO::getDocId, docId)
                        .set(KnowledgeChunkDO::getEnabled, enabledValue)
                        .set(KnowledgeChunkDO::getUpdatedBy, UserContext.getUsername())
        );

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("根据文档ID更新所有Chunk启用状态, kbId={}, docId={}, enabled={}", kbId, docId, enabled);
    }

    @Override
    public List<KnowledgeChunkVO> listByDocId(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        List<KnowledgeChunkDO> chunkDOList = chunkMapper.selectList(
                Wrappers.lambdaQuery(KnowledgeChunkDO.class)
                        .eq(KnowledgeChunkDO::getDocId, docId)
                        .orderByAsc(KnowledgeChunkDO::getChunkIndex)
        );

        return chunkDOList.stream()
                .map(each -> BeanUtil.toBean(each, KnowledgeChunkVO.class))
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteByDocId(String docId) {
        if (docId == null) {
            return;
        }
        chunkMapper.delete(new LambdaQueryWrapper<KnowledgeChunkDO>().eq(KnowledgeChunkDO::getDocId, docId));
    }

    private void doRebuildByDocId(String docId) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("开始重建文档向量, kbId={}, docId={}", kbId, docId);

        // 1. Milvus 先删除该 doc 下所有向量
        vectorStoreService.deleteDocumentVectors(kbId, docId);

        // 2. 读取 MySQL enabled=1 的 chunks
        List<KnowledgeChunkDO> enabledChunks = chunkMapper.selectList(
                new LambdaQueryWrapper<KnowledgeChunkDO>()
                        .eq(KnowledgeChunkDO::getDocId, docId)
                        .eq(KnowledgeChunkDO::getEnabled, 1)
                        .orderByAsc(KnowledgeChunkDO::getChunkIndex)
        );

        if (enabledChunks.isEmpty()) {
            log.warn("文档下没有启用的 Chunk，跳过向量重建, kbId={}, docId={}", kbId, docId);
            return;
        }

        // 3. 重新向量化并重建索引
        List<VectorChunk> chunks = enabledChunks.stream()
                .map(
                        each -> VectorChunk.builder()
                                .content(each.getContent())
                                .index(each.getChunkIndex())
                                .chunkId(IdUtil.getSnowflakeNextIdStr())
                                .build()
                )
                .collect(Collectors.toList());

        attachEmbeddings(chunks, resolveEmbeddingModel(documentDO.getKbId()));

        vectorStoreService.indexDocumentChunks(kbId, docId, chunks);

        log.info("重建文档向量成功, kbId={}, docId={}, chunkCount={}", kbId, docId, enabledChunks.size());
    }

    // ==================== 私有方法 ====================

    /**
     * 批量更新启用状态
     */
    private void batchUpdateEnabled(String docId, KnowledgeChunkBatchRequest requestParam, boolean enabled) {
        KnowledgeDocumentDO documentDO = documentMapper.selectById(docId);
        Assert.notNull(documentDO, () -> new ClientException("文档不存在"));
        validateDocumentEnabledForChunkEnable(documentDO, enabled);

        List<KnowledgeChunkDO> chunks;
        if (requestParam == null || requestParam.getChunkIds() == null || requestParam.getChunkIds().isEmpty()) {
            // 操作文档下所有 chunk
            chunks = chunkMapper.selectList(
                    new LambdaQueryWrapper<KnowledgeChunkDO>()
                            .eq(KnowledgeChunkDO::getDocId, docId)
            );
        } else {
            // 操作指定 chunk
            chunks = chunkMapper.selectByIds(requestParam.getChunkIds());
            // 校验所有 chunk 都属于该文档
            chunks.forEach(c -> {
                if (!c.getDocId().equals(Long.parseLong(docId))) {
                    throw new ClientException("Chunk " + c.getId() + " 不属于文档 " + docId);
                }
            });
        }

        int enabledValue = enabled ? 1 : 0;
        List<Long> needUpdateIds = new ArrayList<>();

        for (KnowledgeChunkDO chunk : chunks) {
            if (!chunk.getEnabled().equals(enabledValue)) {
                chunk.setEnabled(enabledValue);
                chunk.setUpdatedBy(UserContext.getUsername());
                chunkMapper.updateById(chunk);
                needUpdateIds.add(chunk.getId());
            }
        }

        String kbId = String.valueOf(documentDO.getKbId());
        log.info("批量{}Chunk 成功, kbId={}, docId={}, count={}", enabled ? "启用" : "禁用", kbId, docId, needUpdateIds.size());

        if (enabled) {
            doRebuildByDocId(docId);
        } else {
            for (Long chunkId : needUpdateIds) {
                deleteChunkFromMilvus(kbId, String.valueOf(chunkId));
            }
        }
    }

    /**
     * 启用 chunk 前必须保证所属文档为启用状态
     */
    private void validateDocumentEnabledForChunkEnable(KnowledgeDocumentDO documentDO, boolean enableChunk) {
        if (!enableChunk) {
            return;
        }
        if (!Integer.valueOf(1).equals(documentDO.getEnabled())) {
            throw new ClientException("文档未启用，无法启用Chunk，请先启用文档");
        }
    }

    /**
     * 将单个 chunk 同步到 Milvus
     */
    private void syncChunkToMilvus(String kbId, String docId, KnowledgeChunkDO chunkDO, String embeddingModel) {
        List<Float> embedding = embedContent(chunkDO.getContent(), embeddingModel);
        float[] vector = toArray(embedding);

        VectorChunk chunk = VectorChunk.builder()
                .index(chunkDO.getChunkIndex())
                .content(chunkDO.getContent())
                .chunkId(String.valueOf(chunkDO.getId()))
                .embedding(vector)
                .build();
        vectorStoreService.indexDocumentChunks(kbId, docId, List.of(chunk));

        log.debug("同步 Chunk 到 Milvus 成功, kbId={}, docId={}, chunkId={}", kbId, docId, chunkDO.getId());
    }

    /**
     * 从 Milvus 删除单个 chunk
     */
    private void deleteChunkFromMilvus(String kbId, String chunkId) {
        vectorStoreService.deleteChunkById(kbId, chunkId);
        log.debug("从 Milvus 删除 Chunk, kbId={}, chunkId={}", kbId, chunkId);
    }

    /**
     * 计算内容哈希（SHA-256）
     */
    private String calculateHash(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 算法不可用", e);
        }
    }

    /**
     * List<Float> 转 float[]
     */
    private static float[] toArray(List<Float> list) {
        float[] arr = new float[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }

    private void attachEmbeddings(List<VectorChunk> chunks, String embeddingModel) {
        if (CollUtil.isEmpty(chunks)) {
            return;
        }
        List<String> texts = chunks.stream().map(VectorChunk::getContent).toList();
        List<List<Float>> vectors = embedBatch(texts, embeddingModel);
        if (vectors == null || vectors.size() != chunks.size()) {
            throw new ServiceException("向量结果数量不匹配");
        }
        for (int i = 0; i < chunks.size(); i++) {
            chunks.get(i).setEmbedding(toArray(vectors.get(i)));
        }
    }

    private List<Float> embedContent(String content, String embeddingModel) {
        return StrUtil.isBlank(embeddingModel)
                ? embeddingService.embed(content)
                : embeddingService.embed(content, embeddingModel);
    }

    private List<List<Float>> embedBatch(List<String> texts, String embeddingModel) {
        return StrUtil.isBlank(embeddingModel)
                ? embeddingService.embedBatch(texts)
                : embeddingService.embedBatch(texts, embeddingModel);
    }

    private String resolveEmbeddingModel(Long kbId) {
        if (kbId == null) {
            return null;
        }
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        return kbDO != null ? kbDO.getEmbeddingModel() : null;
    }

    private Integer resolveTokenCount(String content) {
        if (!StringUtils.hasText(content)) {
            return 0;
        }
        return tokenCounterService.countTokens(content);
    }

    private void fillTokenCountsIfMissing(List<KnowledgeChunkDO> chunks) {
        if (CollUtil.isEmpty(chunks)) {
            return;
        }
        for (KnowledgeChunkDO chunk : chunks) {
            if (chunk.getTokenCount() != null) {
                continue;
            }
            Integer tokenCount = resolveTokenCount(chunk.getContent());
            if (tokenCount == null) {
                continue;
            }
            chunk.setTokenCount(tokenCount);
            KnowledgeChunkDO update = new KnowledgeChunkDO();
            update.setId(chunk.getId());
            update.setTokenCount(tokenCount);
            chunkMapper.updateById(update);
        }
    }
}

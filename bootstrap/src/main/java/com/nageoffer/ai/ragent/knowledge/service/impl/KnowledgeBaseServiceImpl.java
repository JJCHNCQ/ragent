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
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeBaseCreateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeBasePageRequest;
import com.nageoffer.ai.ragent.knowledge.controller.request.KnowledgeBaseUpdateRequest;
import com.nageoffer.ai.ragent.knowledge.controller.vo.KnowledgeBaseVO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeBaseDO;
import com.nageoffer.ai.ragent.knowledge.dao.entity.KnowledgeDocumentDO;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeBaseMapper;
import com.nageoffer.ai.ragent.knowledge.dao.mapper.KnowledgeDocumentMapper;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.exception.ClientException;
import com.nageoffer.ai.ragent.framework.exception.ServiceException;
import com.nageoffer.ai.ragent.rag.core.vector.VectorSpaceId;
import com.nageoffer.ai.ragent.rag.core.vector.VectorSpaceSpec;
import com.nageoffer.ai.ragent.rag.core.vector.VectorStoreAdmin;
import com.nageoffer.ai.ragent.knowledge.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseServiceImpl implements KnowledgeBaseService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final VectorStoreAdmin vectorStoreAdmin;
    private final S3Client s3Client;

    /**
     * 创建知识库（全链路入口）
     * 
     * 【事务注解】@Transactional
     * - 保证 MySQL 元数据写入的原子性
     * - 注意：S3 和 Milvus 操作不在 Spring 事务范围内，可能出现部分失败
     * 
     * 【执行流程】
     * 1. MySQL: 校验知识库名称唯一性
     * 2. MySQL: 插入知识库元数据记录
     * 3. RestFS(S3): 创建文件存储桶（用于存储原始文档）
     * 4. Milvus: 创建向量 Collection（用于存储向量索引）
     * 
     * 【涉及的中间件/开源工具】
     * - MySQL: 存储知识库元数据（名称、Embedding 模型、Collection 名称等）
     * - RestFS: 基于 S3 协议的对象存储，用于存储原始文档文件
     * - Milvus: 向量数据库，用于存储文档分块的向量索引
     * 
     * @param requestParam 创建请求参数
     * @return 知识库 ID
     */
    @Transactional
    @Override
    public String create(KnowledgeBaseCreateRequest requestParam) {
        // ========== 步骤 1: MySQL - 知识库名称唯一性校验 ==========
        // 去除名称中的空格，避免重复（如："人力资源 知识库" → "人力资源知识库"）
        String name = requestParam.getName().replaceAll("\\s+", "");
        
        // 查询 MySQL，检查是否存在同名且未删除的知识库
        // 使用 MyBatis-Plus 的 LambdaQueryWrapper 进行类型安全的查询
        Long count = knowledgeBaseMapper.selectCount(
                new LambdaQueryWrapper<KnowledgeBaseDO>()
                        .eq(KnowledgeBaseDO::getName, name)           // 名称匹配
                        .eq(KnowledgeBaseDO::getDeleted, 0)           // 未删除状态
        );
        if (count > 0) {
            // 如果已存在，抛出业务异常
            throw new ServiceException("知识库名称已存在：" + requestParam.getName());
        }

        // ========== 步骤 2: MySQL - 插入知识库元数据 ==========
        // 构建知识库实体对象（使用 Builder 模式）
        KnowledgeBaseDO kbDO = KnowledgeBaseDO.builder()
                .name(requestParam.getName())                                    // 知识库名称
                .embeddingModel(requestParam.getEmbeddingModel())                // 嵌入模型标识（如：qwen3-embedding:8b-fp16）
                .collectionName(requestParam.getCollectionName())                // Milvus Collection 名称（后续用于向量存储）
                .createdBy(UserContext.getUsername())                            // 从上下文获取当前用户
                .updatedBy(UserContext.getUsername())                            // 更新用户
                .deleted(0)                                                      // 0-正常，1-删除（逻辑删除标记）
                .build();

        // 插入 MySQL 数据库（使用 MyBatis-Plus 的 BaseMapper）
        knowledgeBaseMapper.insert(kbDO);

        // ========== 步骤 3: RestFS(S3) - 创建对象存储桶 ==========
        // 使用 Collection 名称作为存储桶名称（保持一致性，便于管理）
        String bucketName = requestParam.getCollectionName();
        try {
            // 调用 AWS S3 SDK 创建存储桶
            // RestFS 兼容 S3 协议，因此使用 S3Client 进行调用
            // 作用：存储后续上传的原始文档文件（PDF、Word、Markdown 等）
            s3Client.createBucket(builder -> builder.bucket(bucketName));
            log.info("成功创建 RestFS 存储桶，Bucket 名称：{}", bucketName);
        } catch (BucketAlreadyOwnedByYouException | BucketAlreadyExistsException e) {
            // 异常处理：存储桶名称冲突
            if (e instanceof BucketAlreadyOwnedByYouException) {
                // 当前用户已拥有该名称的存储桶（幂等场景）
                log.error("RestFS 存储桶已存在，Bucket 名称：{}", bucketName, e);
            } else {
                // 其他用户已拥有该名称的存储桶（命名冲突）
                log.error("RestFS 存储桶已存在但由其他账户拥有，Bucket 名称：{}", bucketName, e);
            }
            throw new ServiceException("存储桶名称已被占用：" + bucketName);
        }

        // ========== 步骤 4: Milvus - 创建向量 Collection ==========
        // 构建向量空间规格说明（跨引擎的抽象封装）
        VectorSpaceSpec spaceSpec = VectorSpaceSpec.builder()
                .spaceId(VectorSpaceId.builder()
                        .logicalName(requestParam.getCollectionName())  // 逻辑名称（Milvus Collection 名）
                        .build())
                .remark(requestParam.getName())  // 备注信息（知识库名称）
                .build();
        
        // 调用 VectorStoreAdmin 确保向量空间存在（不存在则创建）
        // 内部会调用 Milvus SDK 创建 Collection，定义 Schema 和索引
        vectorStoreAdmin.ensureVectorSpace(spaceSpec);

        // 返回知识库 ID（用于后续操作，如上传文档到该知识库）
        return String.valueOf(kbDO.getId());
    }

    @Override
    public void update(KnowledgeBaseUpdateRequest requestParam) {
        KnowledgeBaseDO kb = knowledgeBaseMapper.selectById(requestParam.getId());
        if (kb == null || kb.getDeleted() != null && kb.getDeleted() == 1) {
            throw new IllegalArgumentException("知识库不存在：" + requestParam.getId());
        }

        if (StringUtils.hasText(requestParam.getEmbeddingModel())
                && !requestParam.getEmbeddingModel().equals(kb.getEmbeddingModel())) {

            Long docCount = knowledgeDocumentMapper.selectCount(
                    new LambdaQueryWrapper<KnowledgeDocumentDO>()
                            .eq(KnowledgeDocumentDO::getKbId, requestParam.getId())
                            .gt(KnowledgeDocumentDO::getChunkCount, 0)
                            .eq(KnowledgeDocumentDO::getDeleted, 0)
            );
            if (docCount > 0) {
                throw new IllegalStateException("知识库已存在向量化文档，不允许修改嵌入模型");
            }

            kb.setEmbeddingModel(requestParam.getEmbeddingModel());
        }

        if (StringUtils.hasText(requestParam.getName())) {
            kb.setName(requestParam.getName());
        }

        kb.setUpdatedBy(UserContext.getUsername());
        knowledgeBaseMapper.updateById(kb);
    }

    @Override
    public void rename(String kbId, KnowledgeBaseUpdateRequest requestParam) {
        KnowledgeBaseDO kb = knowledgeBaseMapper.selectById(kbId);
        if (kb == null || kb.getDeleted() != null && kb.getDeleted() == 1) {
            throw new ClientException("知识库不存在");
        }

        if (!StringUtils.hasText(requestParam.getName())) {
            throw new ClientException("知识库名称不能为空");
        }

        // 名称重复校验（排除当前知识库）
        String name = requestParam.getName().replaceAll("\\s+", "");
        Long count = knowledgeBaseMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                        .eq(KnowledgeBaseDO::getName, name)
                        .ne(KnowledgeBaseDO::getId, kbId)
                        .eq(KnowledgeBaseDO::getDeleted, 0)
        );
        if (count > 0) {
            throw new ServiceException("知识库名称已存在：" + requestParam.getName());
        }

        kb.setName(requestParam.getName());
        kb.setUpdatedBy(UserContext.getUsername());
        knowledgeBaseMapper.updateById(kb);

        log.info("成功重命名知识库, kbId={}, newName={}", kbId, requestParam.getName());
    }

    @Override
    public void delete(String kbId) {
        // 限制删除前需要确保没有文档
        Long docCount = knowledgeDocumentMapper.selectCount(
                Wrappers.lambdaQuery(KnowledgeDocumentDO.class)
                        .eq(KnowledgeDocumentDO::getKbId, kbId)
                        .eq(KnowledgeDocumentDO::getDeleted, 0)
        );
        if (docCount > 0) {
            throw new ClientException("知识库下仍有关联文档，无法删除");
        }

        knowledgeBaseMapper.deleteById(kbId);
    }

    @Override
    public KnowledgeBaseVO queryById(String kbId) {
        KnowledgeBaseDO kbDO = knowledgeBaseMapper.selectById(kbId);
        if (kbDO == null || kbDO.getDeleted() != null && kbDO.getDeleted() == 1) {
            throw new ClientException("知识库不存在");
        }
        return BeanUtil.toBean(kbDO, KnowledgeBaseVO.class);
    }

    @Override
    public IPage<KnowledgeBaseVO> pageQuery(KnowledgeBasePageRequest requestParam) {
        LambdaQueryWrapper<KnowledgeBaseDO> queryWrapper = Wrappers.lambdaQuery(KnowledgeBaseDO.class)
                .like(StringUtils.hasText(requestParam.getName()), KnowledgeBaseDO::getName, requestParam.getName())
                .eq(KnowledgeBaseDO::getDeleted, 0)
                .orderByDesc(KnowledgeBaseDO::getUpdateTime);

        Page<KnowledgeBaseDO> page = new Page<>(requestParam.getCurrent(), requestParam.getSize());
        IPage<KnowledgeBaseDO> result = knowledgeBaseMapper.selectPage(page, queryWrapper);
        Map<Long, Long> docCountMap = new HashMap<>();
        if (CollUtil.isNotEmpty(result.getRecords())) {
            List<Long> kbIds = result.getRecords().stream()
                    .map(KnowledgeBaseDO::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            if (!kbIds.isEmpty()) {
                List<Map<String, Object>> rows = knowledgeDocumentMapper.selectMaps(
                        Wrappers.query(KnowledgeDocumentDO.class)
                                .select("kb_id AS kbId", "COUNT(1) AS docCount")
                                .in("kb_id", kbIds)
                                .eq("deleted", 0)
                                .groupBy("kb_id")
                );
                for (Map<String, Object> row : rows) {
                    Object kbIdValue = row.get("kbId");
                    Object countValue = row.get("docCount");
                    if (kbIdValue == null) {
                        continue;
                    }
                    Long kbId = kbIdValue instanceof Number
                            ? ((Number) kbIdValue).longValue()
                            : Long.parseLong(kbIdValue.toString());
                    Long count = countValue instanceof Number
                            ? ((Number) countValue).longValue()
                            : countValue != null ? Long.parseLong(countValue.toString()) : 0L;
                    docCountMap.put(kbId, count);
                }
            }
        }
        return result.convert(each -> {
            KnowledgeBaseVO vo = BeanUtil.toBean(each, KnowledgeBaseVO.class);
            Long docCount = docCountMap.get(each.getId());
            vo.setDocumentCount(docCount != null ? docCount : 0L);
            return vo;
        });
    }
}

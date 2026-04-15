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

package com.nageoffer.ai.ragent.rag.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.framework.context.UserContext;
import com.nageoffer.ai.ragent.framework.convention.ChatMessage;
import com.nageoffer.ai.ragent.framework.convention.ChatRequest;
import com.nageoffer.ai.ragent.framework.trace.RagTraceContext;
import com.nageoffer.ai.ragent.infra.chat.LLMService;
import com.nageoffer.ai.ragent.infra.chat.StreamCallback;
import com.nageoffer.ai.ragent.infra.chat.StreamCancellationHandle;
import com.nageoffer.ai.ragent.rag.aop.ChatRateLimit;
import com.nageoffer.ai.ragent.rag.core.guidance.GuidanceDecision;
import com.nageoffer.ai.ragent.rag.core.guidance.IntentGuidanceService;
import com.nageoffer.ai.ragent.rag.core.intent.IntentResolver;
import com.nageoffer.ai.ragent.rag.core.memory.ConversationMemoryService;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptContext;
import com.nageoffer.ai.ragent.rag.core.prompt.PromptTemplateLoader;
import com.nageoffer.ai.ragent.rag.core.prompt.RAGPromptService;
import com.nageoffer.ai.ragent.rag.core.retrieve.RetrievalEngine;
import com.nageoffer.ai.ragent.rag.core.rewrite.QueryRewriteService;
import com.nageoffer.ai.ragent.rag.core.rewrite.RewriteResult;
import com.nageoffer.ai.ragent.rag.dto.IntentGroup;
import com.nageoffer.ai.ragent.rag.dto.RetrievalContext;
import com.nageoffer.ai.ragent.rag.dto.SubQuestionIntent;
import com.nageoffer.ai.ragent.rag.service.RAGChatService;
import com.nageoffer.ai.ragent.rag.service.handler.StreamCallbackFactory;
import com.nageoffer.ai.ragent.rag.service.handler.StreamTaskManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.CHAT_SYSTEM_PROMPT_PATH;
import static com.nageoffer.ai.ragent.rag.constant.RAGConstant.DEFAULT_TOP_K;

/**
 * RAG 对话服务默认实现
 * <p>
 * 核心流程：
 * 记忆加载 -> 改写拆分 -> 意图解析 -> 歧义引导 -> 检索(MCP+KB) -> Prompt 组装 -> 流式输出
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RAGChatServiceImpl implements RAGChatService {

    private final LLMService llmService;
    private final RAGPromptService promptBuilder;
    private final PromptTemplateLoader promptTemplateLoader;
    private final ConversationMemoryService memoryService;
    private final StreamTaskManager taskManager;
    private final IntentGuidanceService guidanceService;
    private final StreamCallbackFactory callbackFactory;
    private final QueryRewriteService queryRewriteService;
    private final IntentResolver intentResolver;
    private final RetrievalEngine retrievalEngine;

    /**
     * 流式对话核心方法（完整调用链路）
     *
     * 【Controller 层】
     * - GET /rag/v3/chat
     * - RAGChatController.chat()
     *
     * 【Service 层】
     * - RAGChatServiceImpl.streamChat()
     *
     * 【执行流程】
     * 1. 【Redis】限流检查（@ChatRateLimit 注解）
     * 2. 【ID 生成】生成或使用会话 ID、任务 ID
     * 3. 【MySQL】加载对话历史（memoryService.loadAndAppend）
     * 4. 【LLM】改写问题 + 拆分子问题（queryRewriteService.rewriteWithSplit）
     * 5. 【意图识别】解析用户意图（intentResolver.resolve）
     * 6. 【引导服务】检测歧义并引导（guidanceService.detectAmbiguity）
     * 7. 【条件分支】
     *    - 如果需要引导 → 返回引导提示
     *    - 如果仅系统响应 → 直接返回系统回复
     *    - 否则 → 执行完整 RAG 流程
     * 8. 【Milvus/MCP】执行检索（retrievalEngine.retrieve）
     * 9. 【意图合并】聚合多个意图（intentResolver.mergeIntentGroup）
     * 10. 【LLM】流式生成回复（streamLLMResponse）
     *
     * 【涉及的中间件】
     * - Redis: 限流控制（ChatRateLimit）
     * - MySQL: 对话历史存储（ConversationMemoryService）
     * - LLM: 问题改写、意图识别、回复生成
     * - Milvus: 知识库向量检索
     * - MCP: 外部工具调用
     *
     * 【关键组件】
     * - queryRewriteService: 问题改写与拆分
     * - intentResolver: 意图识别与分类
     * - guidanceService: 歧义检测与引导
     * - retrievalEngine: RAG 检索引擎
     * - promptBuilder: Prompt 组装
     * - llmService: 大模型调用
     *
     * 【异常处理】
     * - 限流时会抛出 ClientException
     * - 任务取消通过 StreamCancellationHandle 处理
     *
     * @param question 用户问题
     * @param conversationId 会话 ID
     * @param deepThinking 是否启用深度思考
     * @param emitter SSE Emitter 用于流式输出
     */
    @Override
    @ChatRateLimit
    public void streamChat(String question, String conversationId, Boolean deepThinking, SseEmitter emitter) {
        // ========== 步骤 1: 初始化 ==========
        // 生成或使用会话 ID（用于多轮对话）
        String actualConversationId = StrUtil.isBlank(conversationId) ? IdUtil.getSnowflakeNextIdStr() : conversationId;
        // 生成或使用任务 ID（用于链路追踪）
        String taskId = StrUtil.isBlank(RagTraceContext.getTaskId())
                ? IdUtil.getSnowflakeNextIdStr()
                : RagTraceContext.getTaskId();
        log.info("开始流式对话，会话ID：{}，任务ID：{}", actualConversationId, taskId);
        boolean thinkingEnabled = Boolean.TRUE.equals(deepThinking);

        // ========== 步骤 2: 创建 SSE 回调 ==========
        // StreamCallback 负责将 LLM 输出流式推送客户端
        StreamCallback callback = callbackFactory.createChatEventHandler(emitter, actualConversationId, taskId);

        // ========== 步骤 3: MySQL - 加载对话历史 ==========
        String userId = UserContext.getUserId();
        // 加载历史消息并追加当前用户问题
        List<ChatMessage> history = memoryService.loadAndAppend(actualConversationId, userId, ChatMessage.user(question));

        // ========== 步骤 4: LLM - 改写问题 + 拆分子问题 ==========
        // 使用 LLM 对问题进行改写（优化表述）和拆分（分解复杂问题）
        RewriteResult rewriteResult = queryRewriteService.rewriteWithSplit(question, history);

        // ========== 步骤 5: 意图识别 ==========
        // 根据改写后的问题识别用户意图，确定需要检索哪些知识库
        List<SubQuestionIntent> subIntents = intentResolver.resolve(rewriteResult);

        // ========== 步骤 6: 引导服务 - 歧义检测 ==========
        // 检测问题是否模糊需要进一步澄清
        GuidanceDecision guidanceDecision = guidanceService.detectAmbiguity(rewriteResult.rewrittenQuestion(), subIntents);
        if (guidanceDecision.isPrompt()) {
            // 需要澄清，返回引导提示给用户
            callback.onContent(guidanceDecision.getPrompt());
            callback.onComplete();
            return;
        }

        // ========== 步骤 7: 检查是否仅需要系统响应 ==========
        // 如果所有意图都指向系统提示（不检索知识库），直接返回系统回复
        boolean allSystemOnly = subIntents.stream()
                .allMatch(si -> intentResolver.isSystemOnly(si.nodeScores()));
        if (allSystemOnly) {
            // 提取系统提示模板
            String customPrompt = subIntents.stream()
                    .flatMap(si -> si.nodeScores().stream())
                    .map(ns -> ns.getNode().getPromptTemplate())
                    .filter(StrUtil::isNotBlank)
                    .findFirst()
                    .orElse(null);
            // 直接调用 LLM 生成系统回复（不检索知识库）
            StreamCancellationHandle handle = streamSystemResponse(rewriteResult.rewrittenQuestion(), history, customPrompt, callback);
            taskManager.bindHandle(taskId, handle);
            return;
        }

        // ========== 步骤 8: Milvus/MCP - 执行检索 ==========
        // 遍历各意图，从 Milvus 检索相关文档，从 MCP 获取外部数据
        RetrievalContext ctx = retrievalEngine.retrieve(subIntents, DEFAULT_TOP_K);
        if (ctx.isEmpty()) {
            // 无相关文档，返回默认回复
            String emptyReply = "未检索到与问题相关的文档内容。";
            callback.onContent(emptyReply);
            callback.onComplete();
            return;
        }

        // ========== 步骤 9: 意图合并 ==========
        // 聚合多个意图的检索结果，用于后续 Prompt 组装
        IntentGroup mergedGroup = intentResolver.mergeIntentGroup(subIntents);

        // ========== 步骤 10: LLM - 流式生成回复 ==========
        // 组装 Prompt 并流式调用 LLM，将输出通过 SSE 推送给客户端
        StreamCancellationHandle handle = streamLLMResponse(
                rewriteResult,
                ctx,
                mergedGroup,
                history,
                thinkingEnabled,
                callback
        );
        // 绑定任务句柄，支持后续取消
        taskManager.bindHandle(taskId, handle);
    }

    @Override
    public void stopTask(String taskId) {
        taskManager.cancel(taskId);
    }

    // ==================== LLM 响应 ====================

    /**
     * 系统响应流式生成（不检索知识库）
     *
     * 【使用场景】
     * 当用户意图仅需要系统预设回复（如问候、帮助说明等）时调用
     *
     * 【执行流程】
     * 1. 【Prompt】加载系统提示模板
     * 2. 【消息组装】组装历史消息 + 系统提示 + 当前问题
     * 3. 【LLM】流式调用大模型生成回复
     *
     * 【参数说明】
     * @param question 当前用户问题
     * @param history 对话历史
     * @param customPrompt 自定义提示模板（可选）
     * @param callback SSE 回调
     * @return 取消句柄
     */
    private StreamCancellationHandle streamSystemResponse(String question, List<ChatMessage> history,
                                                          String customPrompt, StreamCallback callback) {
        // ========== 步骤 1: 加载系统提示模板 ==========
        String systemPrompt = StrUtil.isNotBlank(customPrompt)
                ? customPrompt
                : promptTemplateLoader.load(CHAT_SYSTEM_PROMPT_PATH);

        // ========== 步骤 2: 组装消息列表 ==========
        // 格式：系统提示 + 历史消息（不含最后一条用户问题）+ 用户问题
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));
        if (CollUtil.isNotEmpty(history)) {
            messages.addAll(history.subList(0, history.size() - 1));
        }
        messages.add(ChatMessage.user(question));

        // ========== 步骤 3: 构建请求并调用 LLM ==========
        ChatRequest req = ChatRequest.builder()
                .messages(messages)
                .temperature(0.7D)
                .thinking(false)
                .build();
        return llmService.streamChat(req, callback);
    }

    /**
     * RAG 响应流式生成（完整 RAG 流程）
     *
     * 【使用场景】
     * 当需要从知识库检索相关内容并结合生成回复时调用
     *
     * 【执行流程】
     * 1. 【Prompt 组装】构建包含检索上下文的结构化 Prompt
     * 2. 【LLM】流式调用大模型生成回复
     *
     * 【检索上下文内容】
     * - mcpContext: MCP 外部工具返回的上下文
     * - kbContext: 知识库检索返回的文档内容
     * - intentChunks: 按意图聚合的文档块
     *
     * 【参数说明】
     * @param rewriteResult 改写后的问题及子问题
     * @param ctx 检索上下文
     * @param intentGroup 合并后的意图组
     * @param history 对话历史
     * @param deepThinking 是否启用深度思考
     * @param callback SSE 回调
     * @return 取消句柄
     */
    private StreamCancellationHandle streamLLMResponse(RewriteResult rewriteResult, RetrievalContext ctx,
                                                       IntentGroup intentGroup, List<ChatMessage> history,
                                                       boolean deepThinking, StreamCallback callback) {
        // ========== 步骤 1: 构建 Prompt 上下文 ==========
        // 将检索到的知识库内容和 MCP 上下文封装
        PromptContext promptContext = PromptContext.builder()
                .question(rewriteResult.rewrittenQuestion())
                .mcpContext(ctx.getMcpContext())
                .kbContext(ctx.getKbContext())
                .mcpIntents(intentGroup.mcpIntents())
                .kbIntents(intentGroup.kbIntents())
                .intentChunks(ctx.getIntentChunks())
                .build();

        // ========== 步骤 2: 组装结构化消息 ==========
        // 生成包含检索上下文的完整 Prompt
        List<ChatMessage> messages = promptBuilder.buildStructuredMessages(
                promptContext,
                history,
                rewriteResult.rewrittenQuestion(),
                rewriteResult.subQuestions()  // 传入子问题列表
        );

        // ========== 步骤 3: 构建 LLM 请求 ==========
        // MCP 场景降低温度增加稳定性
        ChatRequest chatRequest = ChatRequest.builder()
                .messages(messages)
                .thinking(deepThinking)
                .temperature(ctx.hasMcp() ? 0.3D : 0D)  // MCP 场景稍微放宽温度
                .topP(ctx.hasMcp() ? 0.8D : 1D)
                .build();

        // ========== 步骤 4: 流式调用 LLM ==========
        return llmService.streamChat(chatRequest, callback);
    }
}

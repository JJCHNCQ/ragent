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

package com.nageoffer.ai.ragent.rag.controller;

import com.nageoffer.ai.ragent.framework.convention.Result;
import com.nageoffer.ai.ragent.framework.idempotent.IdempotentSubmit;
import com.nageoffer.ai.ragent.framework.web.Results;
import com.nageoffer.ai.ragent.rag.service.RAGChatService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * RAG 对话控制器
 * 提供流式问答与任务取消接口
 */
@RestController
@RequiredArgsConstructor
public class RAGChatController {

    private final RAGChatService ragChatService;

    /**
     * 发起 SSE 流式对话接口（完整调用链路）
     *
     * 【Controller 层】
     * - GET /rag/v3/chat
     * - RAGChatController.chat()
     *
     * 【Service 层】
     * - RAGChatServiceImpl.streamChat()
     *
     * 【执行流程】（按顺序）
     * 1. 【Session】创建 SSE 连接
     * 2. 【MySQL】加载对话历史
     * 3. 【LLM】改写问题 + 拆分子问题
     * 4. 【意图识别】解析用户意图
     * 5. 【引导服务】检测是否需要歧义引导
     * 6. 【Milvus/MCP】执行检索获取上下文
     * 7. 【Prompt】组装完整 Prompt
     * 8. 【LLM】流式调用大模型生成回复
     *
     * 【涉及的中间件】
     * - SSE: 服务端推送（流式响应）
     * - MySQL: 存储对话历史
     * - Redis: 限流控制
     * - LLM: 大模型（GPT/Claude 等）
     * - Milvus: 向量检索
     * - MCP: 外部工具调用
     *
     * 【参数说明】
     * @param question 用户问题
     * @param conversationId 会话 ID（为空则创建新会话）
     * @param deepThinking 是否启用深度思考
     * @param emitter SSE Emitter 用于流式输出
     */
    @IdempotentSubmit(
            key = "T(com.nageoffer.ai.ragent.framework.context.UserContext).getUserId()",
            message = "当前会话处理中，请稍后再发起新的对话"
    )
    @GetMapping(value = "/rag/v3/chat", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chat(@RequestParam String question,
                           @RequestParam(required = false) String conversationId,
                           @RequestParam(required = false, defaultValue = "false") Boolean deepThinking) {
        SseEmitter emitter = new SseEmitter(0L);
        ragChatService.streamChat(question, conversationId, deepThinking, emitter);
        return emitter;
    }

    /**
     * 停止指定任务
     */
    @IdempotentSubmit
    @PostMapping(value = "/rag/v3/stop")
    public Result<Void> stop(@RequestParam String taskId) {
        ragChatService.stopTask(taskId);
        return Results.success();
    }
}

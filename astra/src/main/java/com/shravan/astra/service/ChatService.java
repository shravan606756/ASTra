package com.shravan.astra.service;

import com.shravan.astra.dto.request.ChatRequest;
import com.shravan.astra.dto.response.ChatResponse;

public interface ChatService {

    ChatResponse answer(ChatRequest request);
}


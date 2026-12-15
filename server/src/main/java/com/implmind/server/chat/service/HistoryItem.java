package com.implmind.server.chat.service;

/** 传给 Python 的一条历史消息（{@code role} 只会是 {@code user} 或 {@code assistant}）。 */
public record HistoryItem(String role, String content) {}

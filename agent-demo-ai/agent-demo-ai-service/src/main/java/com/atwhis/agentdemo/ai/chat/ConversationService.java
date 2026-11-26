package com.atwhis.agentdemo.ai.chat;

import com.atwhis.agentdemo.ai.tool.ToolResultRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Service
@Slf4j
@RequiredArgsConstructor
public class ConversationService {
    private static final int WINDOW_MESSAGES = 20;
    private static final int RECENT_MESSAGES = 8;
    private static final int HISTORY_BYTES = 24_000;
    private static final int SUMMARY_BYTES = 2_000;

    private final ToolResultRecorder recorder;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public ToolResultRecorder.Turn begin(String cid) {
        while (true) {
            Session session = sessions.computeIfAbsent(cid, key -> new Session());
            synchronized (session) {
                if (session.cleared) {
                    continue;
                }
                if (session.active != null) {
                    throw new ConversationBusyException();
                }
                var turn = recorder.open(UUID.randomUUID().toString(), cid);
                session.active = turn;
                session.retained.addLast(turn.turnId);
                while (session.retained.size() > 10) {
                    recorder.clear(session.retained.removeFirst());
                }
                return turn;
            }
        }
    }

    public List<Message> history(String cid) {
        Session session = sessions.get(cid);
        if (session == null) {
            return List.of();
        }
        synchronized (session) {
            if (session.cleared) {
                return List.of();
            }
            return session.boundedHistory();
        }
    }

    Mono<List<Message>> prepareHistory(ToolResultRecorder.Turn turn, Function<List<Message>, Mono<String>> summarize) {
        Session session = sessions.get(turn.conversationId);
        if (session == null) {
            return Mono.empty();
        }
        List<Message> source;
        int cut;
        synchronized (session) {
            if (session.active != turn) {
                return Mono.empty();
            }
            int fallbackCut = session.cutToFit(0, HISTORY_BYTES - size(session.summary));
            if (session.messages.size() < WINDOW_MESSAGES && fallbackCut == 0) {
                return Mono.just(session.snapshot(session.messages));
            }
            int oldestRecent = Math.max(0, session.messages.size() - RECENT_MESSAGES);
            cut = session.cutToFit(oldestRecent, HISTORY_BYTES - SUMMARY_BYTES);
            source = session.snapshot(session.messages.subList(0, cut));
        }

        return Mono.defer(() -> summarize.apply(source))
                .timeout(Duration.ofSeconds(5))
                .onErrorResume(error -> {
                    log.warn("会话摘要降级: turnId={}, reason={}", turn.turnId, error.getClass().getSimpleName());
                    return Mono.empty();
                })
                .defaultIfEmpty("")
                .flatMap(text -> {
                    synchronized (session) {
                        if (session.active != turn || !turn.running()) {
                            return Mono.empty();
                        }
                        String summary = "早期会话摘要（以最近消息为准）：" + text.strip();
                        if (!text.isBlank() && size(summary) <= SUMMARY_BYTES) {
                            session.summary = summary;
                            session.messages.subList(0, cut).clear();
                        }
                        return Mono.just(session.boundedHistory());
                    }
                });
    }

    private static int size(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    public boolean complete(ToolResultRecorder.Turn turn, String question, String answer) {
        Session session = sessions.get(turn.conversationId);
        if (session == null) {
            return false;
        }
        synchronized (session) {
            if (session.active != turn || !turn.running()) {
                return false;
            }
            if (session.messages.size() == WINDOW_MESSAGES) {
                session.messages.subList(0, 2).clear();
            }
            session.messages.add(new UserMessage(question));
            session.messages.add(new AssistantMessage(answer));
            session.active = null;
            turn.close("COMPLETED");
            return true;
        }
    }

    public void finish(ToolResultRecorder.Turn turn, String status) {
        Session session = sessions.get(turn.conversationId);
        if (session != null) {
            synchronized (session) {
                if (session.active == turn) {
                    session.active = null;
                    turn.close(status);
                }
            }
        }
    }

    public void clear(String cid) {
        Session session = sessions.get(cid);
        if (session != null) {
            synchronized (session) {
                if (session.cleared) {
                    return;
                }
                session.cleared = true;
                if (session.active != null) {
                    var turn = session.active;
                    session.active = null;
                    turn.close("CANCELLED");
                }
                session.retained.forEach(recorder::clear);
                sessions.remove(cid, session);
            }
        }
    }

    private static final class Session {
        private ToolResultRecorder.Turn active;
        private final Deque<String> retained = new ArrayDeque<>();
        private boolean cleared;
        private String summary = "";
        private final List<Message> messages = new ArrayList<>();

        private List<Message> boundedHistory() {
            int start = cutToFit(0, HISTORY_BYTES - size(summary));
            return snapshot(messages.subList(start, messages.size()));
        }

        private int cutToFit(int start, int budget) {
            int remaining = budget;
            for (int end = messages.size(); end > start; end -= 2) {
                remaining -= size(messages.get(end - 1).getText());
                remaining -= size(messages.get(end - 2).getText());
                if (remaining < 0) {
                    return end;
                }
            }
            return start;
        }

        private List<Message> snapshot(List<Message> turns) {
            if (summary.isEmpty()) {
                return List.copyOf(turns);
            }
            List<Message> result = new ArrayList<>();
            result.add(new AssistantMessage(summary));
            result.addAll(turns);
            return List.copyOf(result);
        }
    }

    static final class ConversationBusyException extends IllegalStateException {
        ConversationBusyException() {
            super("当前会话正在生成，请先停止或等待完成。");
        }
    }
}

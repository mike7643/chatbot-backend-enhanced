package com.comprehensive.eureka.chatbot.langchain.repository;

import com.comprehensive.eureka.chatbot.chatroom.entity.ChatRoom;
import com.comprehensive.eureka.chatbot.chatroom.repository.ChatRoomRepository;
import com.comprehensive.eureka.chatbot.langchain.entity.ChatMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 채팅 이력 페이지 조회 쿼리를 실제 MySQL에서 검증한다. */
@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ChatMessageRepositoryMySqlTest {

    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    static {
        MYSQL.start();
    }

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
    }

    @Autowired private ChatMessageRepository chatMessageRepository;
    @Autowired private ChatRoomRepository chatRoomRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void 저장_순서와_시간_순서가_어긋나도_커서보다_이전_시간의_메시지만_조회한다() {
        ChatRoom room = newRoom(7L);
        ChatMessage earlier = save(room, 7L, 100L);
        save(room, 7L, 300L); // 커서보다 먼저 저장됐지만(id가 작음) 시간은 커서보다 뒤
        ChatMessage cursor = save(room, 7L, 200L);
        chatMessageRepository.flush();

        List<ChatMessage> page = chatMessageRepository.findPriorMessages(
                room.getChatRoomId(), 7L, cursor.getTimestamp(), cursor.getId(), PageRequest.of(0, 10));

        assertThat(page).extracting(ChatMessage::getId).containsExactly(earlier.getId());
    }

    @Test
    void 커서와_timestamp가_같은_메시지는_id_내림차순으로_이어서_조회한다() {
        ChatRoom room = newRoom(8L);
        ChatMessage older = save(room, 8L, 100L);
        ChatMessage tiedFirst = save(room, 8L, 200L);
        ChatMessage tiedSecond = save(room, 8L, 200L);
        ChatMessage cursor = save(room, 8L, 200L);
        chatMessageRepository.flush();

        List<ChatMessage> page = chatMessageRepository.findPriorMessages(
                room.getChatRoomId(), 8L, cursor.getTimestamp(), cursor.getId(), PageRequest.of(0, 10));

        assertThat(page).extracting(ChatMessage::getId)
                .containsExactly(tiedSecond.getId(), tiedFirst.getId(), older.getId());
    }

    @Test
    void 최근_메시지는_timestamp가_같으면_id_내림차순으로_조회한다() {
        ChatRoom room = newRoom(9L);
        ChatMessage first = save(room, 9L, 200L);
        ChatMessage second = save(room, 9L, 200L);
        ChatMessage third = save(room, 9L, 200L);
        chatMessageRepository.flush();

        List<ChatMessage> page = chatMessageRepository.findRecentMessages(room.getChatRoomId(), 9L, PageRequest.of(0, 10));

        assertThat(page).extracting(ChatMessage::getId)
                .containsExactly(third.getId(), second.getId(), first.getId());
    }

    @Test
    void 같은_초에_저장된_메시지가_많아도_페이지를_넘기며_모두_한_번씩_조회한다() {
        // timestamp는 초 단위라, 질문과 바로 이어진 챗봇 응답처럼 같은 초에 저장된 메시지가 흔하다
        ChatRoom room = newRoom(12L);
        List<Long> savedNewestFirst = new java.util.ArrayList<>();
        for (long timestamp : new long[]{100, 100, 100, 101, 101, 101, 101, 102, 102, 103}) {
            savedNewestFirst.add(0, save(room, 12L, timestamp).getId());
        }
        chatMessageRepository.flush();

        List<Long> paged = new java.util.ArrayList<>();
        List<ChatMessage> page = chatMessageRepository.findRecentMessages(room.getChatRoomId(), 12L, PageRequest.of(0, 3));
        while (!page.isEmpty()) {
            page.forEach(message -> paged.add(message.getId()));
            ChatMessage last = page.get(page.size() - 1);
            Long cursorTimestamp = chatMessageRepository.findCursorTimestamp(last.getId(), room.getChatRoomId(), 12L).orElseThrow();
            page = chatMessageRepository.findPriorMessages(
                    room.getChatRoomId(), 12L, cursorTimestamp, last.getId(), PageRequest.of(0, 3));
        }

        assertThat(paged).containsExactlyElementsOf(savedNewestFirst);
    }

    @Test
    void 커서_timestamp는_같은_채팅방과_사용자의_메시지에서만_찾는다() {
        ChatRoom room = newRoom(10L);
        ChatRoom otherRoom = newRoom(10L);
        ChatMessage cursor = save(room, 10L, 500L);
        chatMessageRepository.flush();

        assertThat(chatMessageRepository.findCursorTimestamp(cursor.getId(), room.getChatRoomId(), 10L)).contains(500L);
        assertThat(chatMessageRepository.findCursorTimestamp(cursor.getId(), otherRoom.getChatRoomId(), 10L)).isEmpty();
        assertThat(chatMessageRepository.findCursorTimestamp(cursor.getId(), room.getChatRoomId(), 11L)).isEmpty();
    }

    @Test
    void 조회_조건과_정렬에_맞는_복합_인덱스가_생성된다() {
        List<String> columns = jdbcTemplate.queryForList("""
                SELECT column_name
                FROM information_schema.statistics
                WHERE table_schema = DATABASE()
                  AND table_name = 'chat_message'
                  AND index_name = 'idx_chat_message_room_user_timestamp_id'
                ORDER BY seq_in_index
                """, String.class);

        assertThat(columns).containsExactly("chat_room_id", "user_id", "timestamp", "id");
    }

    private ChatRoom newRoom(long userId) {
        return chatRoomRepository.save(new ChatRoom(null, userId, LocalDateTime.of(2026, 1, 1, 0, 0)));
    }

    private ChatMessage save(ChatRoom room, long userId, long timestamp) {
        return chatMessageRepository.save(ChatMessage.builder()
                .chatRoom(room)
                .userId(userId)
                .timestamp(timestamp)
                .message("message-" + timestamp)
                .isBot(false)
                .build());
    }
}

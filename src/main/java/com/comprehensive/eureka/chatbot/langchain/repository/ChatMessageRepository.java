package com.comprehensive.eureka.chatbot.langchain.repository;

import com.comprehensive.eureka.chatbot.langchain.entity.ChatMessage;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {
    ChatMessage findTopByOrderByIdDesc();

    /**
     * 이전 페이지 조회의 기준(커서)이 되는 메시지의 timestamp.
     * 다른 채팅방이나 다른 사용자의 메시지 ID를 커서로 쓰지 못하도록 채팅방·사용자 조건을 함께 건다.
     */
    @Query("SELECT cm.timestamp FROM ChatMessage cm WHERE cm.id = :messageId AND cm.chatRoom.chatRoomId = :chatRoomId AND cm.userId = :userId")
    Optional<Long> findCursorTimestamp(
            @Param("messageId") Long messageId,
            @Param("chatRoomId") Long chatRoomId,
            @Param("userId") Long userId
    );

    /**
     * 커서보다 앞선 메시지를 (timestamp, id) 내림차순으로 조회한다.
     * 정렬 기준과 커서 조건을 같은 (timestamp, id)로 맞춰야, timestamp가 같거나 저장 순서와 시간 순서가 어긋난 메시지도
     * 빠지거나 중복되지 않는다. 조건과 정렬은 (chat_room_id, user_id, timestamp, id) 인덱스를 그대로 탄다.
     */
    @Query("SELECT cm FROM ChatMessage cm WHERE cm.chatRoom.chatRoomId = :chatRoomId AND cm.userId = :userId " +
            "AND (cm.timestamp < :cursorTimestamp OR (cm.timestamp = :cursorTimestamp AND cm.id < :cursorId)) " +
            "ORDER BY cm.timestamp DESC, cm.id DESC")
    List<ChatMessage> findPriorMessages(
            @Param("chatRoomId") Long chatRoomId,
            @Param("userId") Long userId,
            @Param("cursorTimestamp") Long cursorTimestamp,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );

    @Query("SELECT cm FROM ChatMessage cm WHERE cm.chatRoom.chatRoomId = :chatRoomId AND cm.userId = :userId ORDER BY cm.timestamp DESC, cm.id DESC")
    List<ChatMessage> findRecentMessages(
            @Param("chatRoomId") Long chatRoomId,
            @Param("userId") Long userId,
            Pageable pageable
    );

    @Query("SELECT m FROM ChatMessage m WHERE m.userId = :userId AND m.isBot = false AND m.timestamp = (" +
            "SELECT MIN(m2.timestamp) FROM ChatMessage m2 WHERE m2.chatRoom.chatRoomId = m.chatRoom.chatRoomId AND m2.userId = :userId AND m2.isBot = false" +
            ") AND m.chatRoom.chatRoomId IN :chatRoomIds")
    List<ChatMessage> findFirstUserMessagesByChatRoomIds(@Param("userId") Long userId,
                                                         @Param("chatRoomIds") List<Long> chatRoomIds);

}

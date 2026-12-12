package dev.daemon.gateway.batch;

import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface OutboxMapper {
    record Event(long id, String eventType, String payload, int attempts) {}

    @Select("""
        SELECT id,event_type,payload,attempts FROM outbox_events
        WHERE status=0 AND next_attempt_at<=NOW(3) ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
        """)
    List<Event> ready();

    @Update("UPDATE outbox_events SET attempts=attempts+1,next_attempt_at=NOW(3)+INTERVAL 30 SECOND WHERE id=#{id}")
    void claim(long id);

    @Update("""
        UPDATE outbox_events SET status=1,next_attempt_at=NOW(3)
        WHERE id=#{id} AND status=0 AND attempts=#{attempt}
        """)
    int sent(long id, int attempt);

    @Update("""
        UPDATE outbox_events SET next_attempt_at=NOW(3)+INTERVAL 2 SECOND
        WHERE id=#{id} AND status=0 AND attempts=#{attempt}
        """)
    void defer(long id, int attempt);

    @Select("SELECT COUNT(*) FROM outbox_events WHERE status=0")
    long pending();

    @Delete("DELETE FROM outbox_events WHERE status=1 AND next_attempt_at<NOW(3)-INTERVAL 7 DAY LIMIT 1000")
    int clean();

    @Select("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id=#{id} AND status=0")
    int outstanding(String id);
}

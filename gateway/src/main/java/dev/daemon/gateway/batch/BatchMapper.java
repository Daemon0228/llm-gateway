package dev.daemon.gateway.batch;

import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface BatchMapper {
    record Job(String id, long userId, long tokenId, String status, int total, int succeeded, int failed) {}
    record Summary(String id, String status, int total, int succeeded, int failed, LocalDateTime createdAt) {}
    record Item(long id, String jobId, String requestId, String body, String status, int attempts,
                String result, String error) {}
    record ItemProgress(String requestId, String status, int attempts, String result, String error,
                        String billingStatus, Long costMicro, Long frozenMicro) {}
    record Ticket(long id, int generation) {}

    @Insert("""
        INSERT INTO batch_jobs(id,user_id,token_id,idempotency_key,status,total)
        VALUES(#{id},#{user},#{token},#{key},'RUNNING',#{size})
        ON DUPLICATE KEY UPDATE id=batch_jobs.id
        """)
    void create(String id, long user, long token, String key, int size);

    @Select("SELECT id FROM batch_jobs WHERE user_id=#{user} AND idempotency_key=#{key} FOR UPDATE")
    String existing(long user, String key);

    @Insert("INSERT INTO batch_items(job_id,request_id,body,status) VALUES(#{job},#{request},JSON_OBJECT('request',CAST(#{body} AS JSON)),'PENDING')")
    void add(String job, String request, String body);

    @Insert("""
        INSERT INTO outbox_events(aggregate_id,event_type,payload)
        SELECT id, 'run', JSON_OBJECT('id',id,'generation',0) FROM batch_items WHERE job_id=#{job}
        """)
    void enqueueAll(String job);

    @Insert("""
        INSERT INTO outbox_events(aggregate_id,event_type,payload)
        VALUES(#{id}, #{route}, JSON_OBJECT('id',#{id},'generation',#{generation}))
        """)
    void enqueue(long id, int generation, String route);

    String JOB = "SELECT id,user_id,token_id,status,total,succeeded,failed FROM batch_jobs WHERE id=#{id}";
    String ITEM = "SELECT id,job_id,request_id,body,status,attempts,result,error FROM batch_items ";

    @Select(JOB + " AND user_id=#{user}")
    Job owned(String id, long user);

    @Select("SELECT created_at FROM batch_jobs WHERE id=#{id} AND user_id=#{user}")
    LocalDateTime cursorTime(long user, String id);

    @Select("""
        <script>
        SELECT id,status,total,succeeded,failed,created_at FROM batch_jobs
        WHERE user_id=#{user}
        <if test="beforeTime != null">
          AND (created_at &lt; #{beforeTime} OR (created_at=#{beforeTime} AND id &lt; #{beforeId}))
        </if>
        ORDER BY created_at DESC, id DESC LIMIT #{limit}
        </script>
        """)
    List<Summary> history(long user, LocalDateTime beforeTime, String beforeId, int limit);

    @Select(JOB + " FOR UPDATE")
    Job lock(String id);

    @Select("""
        <script>
        SELECT i.request_id, i.status, i.attempts,
          <choose><when test="includeResults">i.result</when><otherwise>NULL AS result</otherwise></choose>, i.error,
          CASE b.status WHEN 1 THEN 'RESERVED' WHEN 2 THEN 'SETTLED' WHEN 3 THEN 'RELEASED'
                        ELSE 'NONE' END AS billing_status,
          CASE WHEN b.status=2 THEN b.actual_cost END AS cost_micro,
          CASE WHEN b.status=1 THEN b.pre_charged END AS frozen_micro
        FROM batch_items i
        JOIN batch_jobs j ON j.id=i.job_id
        LEFT JOIN billing_records b ON b.request_id=i.request_id AND b.user_id=j.user_id AND b.token_id=j.token_id
        WHERE i.job_id=#{job} ORDER BY i.id
        </script>
        """)
    List<ItemProgress> itemProgress(String job, boolean includeResults);

    @Select("SELECT job_id FROM batch_items WHERE id=#{id}")
    String jobId(long id);

    @Select(ITEM + " WHERE id=#{id} FOR UPDATE")
    Item item(long id);

    @Update("UPDATE batch_jobs SET status='CANCELLED',finished_at=NOW(3) WHERE id=#{id} AND status='RUNNING'")
    int cancel(String id);

    @Select("""
        SELECT i.request_id FROM batch_items i
        JOIN billing_records b ON b.request_id=i.request_id AND b.status=1
        WHERE i.job_id=#{job} AND i.status='PENDING' AND i.attempts>0 ORDER BY i.id
        """)
    List<String> pendingReservations(String job);

    @Update("UPDATE batch_items SET status='CANCELLED' WHERE job_id=#{job} AND status='PENDING'")
    int cancelPending(String job);

    @Update("""
        UPDATE batch_items SET status='RUNNING',lease_owner=#{owner},lease_until=NOW(3)+INTERVAL 2 MINUTE,
                               attempts=attempts+1
        WHERE id=#{id} AND attempts=#{generation}
          AND (status='PENDING' OR (status='RUNNING' AND lease_until<NOW(3)))
        """)
    int claim(long id, int generation, String owner);

    @Select("""
        SELECT id,attempts AS generation FROM batch_items
        WHERE status='RUNNING' AND lease_until<NOW(3) ORDER BY lease_until LIMIT 100 FOR UPDATE SKIP LOCKED
        """)
    List<Ticket> expired();

    @Update("""
        UPDATE batch_items SET status=#{status},result=#{result},error=#{error},lease_owner=NULL,lease_until=NULL
        WHERE id=#{id} AND status='RUNNING' AND lease_owner=#{owner} AND lease_until>=NOW(3)
        """)
    int write(long id, String owner, String status, String result, String error);

    @Update("""
        UPDATE batch_jobs SET succeeded=succeeded+#{success}, failed=failed+#{failure} WHERE id=#{job}
        """)
    void addProgress(String job, int success, int failure);

    @Update("""
        UPDATE batch_jobs SET status=IF(failed=0,'COMPLETED','PARTIAL'),finished_at=NOW(3)
        WHERE id=#{job} AND status='RUNNING' AND succeeded+failed=total
        """)
    void finish(String job);

    @Update("""
        UPDATE batch_items SET body=JSON_SET(body,'$.quote',CAST(#{quote} AS JSON))
         WHERE id=#{id} AND status='RUNNING' AND lease_owner=#{owner} AND lease_until>=NOW(3)
        """)
    int snapshot(long id, String owner, String quote);

    @Select("SELECT status FROM billing_records WHERE request_id=#{request}")
    Integer bill(String request);
}

package dev.daemon.gateway.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.config.GatewayException;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchProgressTest {
    private final BatchMapper mapper = mock(BatchMapper.class);
    private final BatchController controller = new BatchController(mapper, null, new ObjectMapper());
    private final TokenPrincipal principal = mock(TokenPrincipal.class);

    @Test
    void onlyReloadsResultsWhenCountChangesOrClientRequestsFullDetail() {
        when(principal.userId()).thenReturn(42L);
        when(mapper.owned("job", 42L)).thenReturn(new BatchMapper.Job("job", 42L, 1L, "RUNNING", 2, 1, 0));
        var pending = new BatchMapper.ItemProgress("retry", "PENDING", 1, null, "upstream_timeout", "RESERVED", null, 37L);
        when(mapper.itemProgress("job", false)).thenReturn(List.of(
                new BatchMapper.ItemProgress("done", "SUCCEEDED", 1, null, null, "SETTLED", 8L, null), pending));
        when(mapper.itemProgress("job", true)).thenReturn(List.of(
                new BatchMapper.ItemProgress("done", "SUCCEEDED", 1, "{\"choices\":[]}", null, "SETTLED", 8L, null), pending));

        var unchanged = controller.progress(principal, "job", 1);
        assertEquals(1, unchanged.succeeded());
        assertEquals("8", unchanged.costMicro());
        assertEquals("37", unchanged.frozenMicro());
        assertNull(unchanged.items().getLast().costMicro());
        assertNull(unchanged.items().getFirst().result());
        assertEquals("upstream_timeout", unchanged.items().getLast().error());
        assertTrue(controller.progress(principal, "job", 0).items().getFirst().result().path("choices").isArray());
        assertEquals(controller.progress(principal, "job", 0), controller.progress(principal, "job", null));
    }

    @Test
    void totalsDoNotOverflowAndZeroCostIsDifferentFromNoBill() {
        when(principal.userId()).thenReturn(42L);
        when(mapper.owned("job", 42L)).thenReturn(new BatchMapper.Job("job", 42L, 1L, "PARTIAL", 4, 3, 1));
        when(mapper.itemProgress("job", false)).thenReturn(List.of(
                new BatchMapper.ItemProgress("a", "SUCCEEDED", 1, null, null, "SETTLED", Long.MAX_VALUE, null),
                new BatchMapper.ItemProgress("b", "SUCCEEDED", 1, null, null, "SETTLED", 1L, null),
                new BatchMapper.ItemProgress("c", "SUCCEEDED", 1, null, null, "SETTLED", 0L, null),
                new BatchMapper.ItemProgress("d", "FAILED", 1, null, "invalid_request", "NONE", null, null)));
        var result = controller.progress(principal, "job", 3);
        assertEquals("9223372036854775808", result.costMicro());
        assertEquals("0", result.frozenMicro());
        assertEquals("0", result.items().get(2).costMicro());
        assertNull(result.items().getLast().costMicro());
    }

    @Test
    void doesNotLoadItemsForAnUnownedBatch() {
        when(principal.userId()).thenReturn(42L);
        assertEquals(404, assertThrows(GatewayException.class, () -> controller.progress(principal, "job", 1)).status());
        assertEquals(400, assertThrows(GatewayException.class, () -> controller.progress(principal, "job", -1)).status());
        verify(mapper).owned("job", 42L);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void pollProjectionDoesNotReadStoredResultOrRequestBody() {
        var configuration = new Configuration();
        configuration.addMapper(BatchMapper.class);
        var statement = configuration.getMappedStatement(BatchMapper.class.getName() + ".itemProgress");
        var compact = statement.getBoundSql(Map.of("job", "job", "includeResults", false)).getSql();
        var full = statement.getBoundSql(Map.of("job", "job", "includeResults", true)).getSql();
        assertTrue(compact.contains("NULL AS result"));
        assertFalse(full.contains("NULL AS result"));
        assertFalse(compact.contains("body"));
        assertFalse(full.contains("body"));
    }
}

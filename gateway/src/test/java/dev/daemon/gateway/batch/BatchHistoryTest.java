package dev.daemon.gateway.batch;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.config.GatewayException;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchHistoryTest {
    private static final String CURSOR = "a".repeat(32);
    private final BatchMapper mapper = mock(BatchMapper.class);
    private final BatchController controller = new BatchController(mapper, null, null);
    private final TokenPrincipal principal = mock(TokenPrincipal.class);

    @Test
    void returnsLastVisibleIdAsCursorAndDoesNotExposeLookahead() {
        when(principal.userId()).thenReturn(42L);
        var time = LocalDateTime.of(2026, 1, 1, 0, 0);
        var first = new BatchMapper.Summary(CURSOR, "RUNNING", 1, 0, 0, time);
        var second = new BatchMapper.Summary("b".repeat(32), "COMPLETED", 1, 1, 0, time.minusSeconds(1));
        when(mapper.history(42, null, null, 2)).thenReturn(List.of(first, second));
        when(mapper.cursorTime(42, CURSOR)).thenReturn(time);
        when(mapper.history(42, time, CURSOR, 2)).thenReturn(List.of(second));

        var page = controller.history(principal, 1, null);
        assertEquals(List.of(first), page.items());
        assertEquals(CURSOR, page.nextCursor());
        var lastPage = controller.history(principal, 1, page.nextCursor());
        assertEquals(List.of(second), lastPage.items());
        assertNull(lastPage.nextCursor());
    }

    @Test
    void rejectsInvalidInputBeforeQuerying() {
        assertEquals(400, assertThrows(GatewayException.class, () -> controller.history(principal, 0, null)).status());
        assertEquals(400, assertThrows(GatewayException.class, () -> controller.history(principal, 101, null)).status());
        assertEquals(400, assertThrows(GatewayException.class, () -> controller.history(principal, 1, "bad")).status());
        verifyNoInteractions(mapper);
    }

    @Test
    void missingOwnedCursorDoesNotReturnAnyHistory() {
        when(principal.userId()).thenReturn(42L);
        assertEquals(404, assertThrows(GatewayException.class, () -> controller.history(principal, 1, CURSOR)).status());
        verify(mapper).cursorTime(42, CURSOR);
        verifyNoMoreInteractions(mapper);
    }
}

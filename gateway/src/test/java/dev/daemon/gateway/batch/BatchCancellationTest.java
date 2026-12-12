package dev.daemon.gateway.batch;

import dev.daemon.gateway.auth.TokenPrincipal;
import dev.daemon.gateway.billing.ChargeService;
import dev.daemon.gateway.config.GatewayException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchCancellationTest {
    private final BatchMapper mapper = mock(BatchMapper.class);
    private final ChargeService charges = mock(ChargeService.class);
    private final BatchController controller = new BatchController(mapper, charges, null);
    private final TokenPrincipal principal = mock(TokenPrincipal.class);

    @Test
    void releasesOnlySelectedReservationsWhileHoldingTheJobLock() {
        when(principal.userId()).thenReturn(42L);
        when(mapper.lock("job")).thenReturn(new BatchMapper.Job("job", 42L, 1L, "RUNNING", 4, 1, 0));
        when(mapper.cancel("job")).thenReturn(1);
        when(mapper.pendingReservations("job")).thenReturn(List.of("retry-a", "retry-b"));

        assertEquals(Map.of("id", "job", "status", "CANCELLED"), controller.cancel(principal, "job"));
        var order = inOrder(mapper, charges);
        order.verify(mapper).lock("job");
        order.verify(mapper).cancel("job");
        order.verify(mapper).pendingReservations("job");
        order.verify(charges).release("retry-a");
        order.verify(charges).release("retry-b");
        order.verify(mapper).cancelPending("job");
        verifyNoMoreInteractions(mapper, charges);
    }

    @Test
    void repeatedCancellationDoesNotQueryOrReleaseReservations() {
        when(principal.userId()).thenReturn(42L);
        when(mapper.lock("job")).thenReturn(new BatchMapper.Job("job", 42L, 1L, "CANCELLED", 2, 0, 0));

        assertEquals("CANCELLED", controller.cancel(principal, "job").get("status"));
        verify(mapper).lock("job");
        verify(mapper).cancel("job");
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(charges);
    }

    @Test
    void anotherUserCannotCancelOrReleaseReservations() {
        when(principal.userId()).thenReturn(42L);
        when(mapper.lock("job")).thenReturn(new BatchMapper.Job("job", 43L, 1L, "RUNNING", 2, 0, 0));

        assertEquals(404, assertThrows(GatewayException.class, () -> controller.cancel(principal, "job")).status());
        verify(mapper).lock("job");
        verifyNoMoreInteractions(mapper);
        verifyNoInteractions(charges);
    }
}

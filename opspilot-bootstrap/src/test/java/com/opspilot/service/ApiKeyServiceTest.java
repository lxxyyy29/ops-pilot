package com.opspilot.service;

import com.opspilot.alert.entity.OpsApiKey;
import com.opspilot.alert.mapper.OpsApiAuditMapper;
import com.opspilot.alert.mapper.OpsApiKeyMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.controller.GenericIngestController;
import com.opspilot.security.ApiKeyAuthenticationFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApiKeyServiceTest {

    @Test
    void createKeyStoresOnlySha256HashAndReturnsPlaintextOnce() {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        when(keys.insert(any(OpsApiKey.class))).thenAnswer(inv -> {
            OpsApiKey e = inv.getArgument(0);
            e.setId(42L);
            return 1;
        });

        ApiKeyService svc = new ApiKeyService(keys, audits);
        var created = svc.createKey("cursor-mcp", "viewer");

        assertEquals(42L, created.id());
        assertEquals("VIEWER", created.role());
        assertTrue(created.plainKey().startsWith("opk_"));
        assertEquals(created.plainKey().substring(0, 12), created.keyPrefix());

        ArgumentCaptor<OpsApiKey> captor = ArgumentCaptor.forClass(OpsApiKey.class);
        verify(keys).insert(captor.capture());
        assertNotEquals(created.plainKey(), captor.getValue().getKeyHash());
        assertEquals(ApiKeyAuthenticationFilter.sha256(created.plainKey()), captor.getValue().getKeyHash());
    }

    @Test
    void createKeyRejectsInvalidRoleAndBlankName() {
        ApiKeyService svc = new ApiKeyService(mock(OpsApiKeyMapper.class), mock(OpsApiAuditMapper.class));
        assertThrows(BizException.class, () -> svc.createKey("  ", "VIEWER"));
        assertThrows(BizException.class, () -> svc.createKey("agent", "SUPER_ADMIN"));
    }

    @Test
    void listKeysMergesAuditUsageAndNormalizesBadRole() {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        OpsApiKey k = new OpsApiKey();
        k.setId(7L);
        k.setKeyName("mcp");
        k.setKeyPrefix("opk_abcd1234");
        k.setRole("WEIRD_ROLE");
        k.setEnabled(1);
        when(keys.selectAllOrdered()).thenReturn(List.of(k));
        when(audits.selectUsageStats()).thenReturn(List.of(Map.of(
                "apiKeyId", 7L,
                "totalCalls", 15L,
                "errorCalls", 2L,
                "avgCostMs", 23.4
        )));

        var views = new ApiKeyService(keys, audits).listKeys();
        assertEquals(1, views.size());
        assertEquals("VIEWER", views.get(0).role());
        assertEquals(15L, views.get(0).totalCalls());
        assertEquals(2L, views.get(0).errorCalls());
        assertEquals(23L, views.get(0).avgCostMs());
    }

    @Test
    void normalizeRolePreventsPrivilegeEscalation() {
        assertEquals("VIEWER", ApiKeyAuthenticationFilter.normalizeRole(null));
        assertEquals("VIEWER", ApiKeyAuthenticationFilter.normalizeRole("ROOT"));
        assertEquals("ONCALL_SRE", ApiKeyAuthenticationFilter.normalizeRole("ROLE_oncall_sre"));
        assertEquals("ADMIN", ApiKeyAuthenticationFilter.normalizeRole("admin"));
    }

    @Test
    void ingestUnsupportedSourceThrowsBizExceptionInsteadOf500() {
        GenericIngestController ctrl = new GenericIngestController(List.of(), mock(SignalIngestService.class));
        assertThrows(BizException.class, () -> ctrl.ingest("unknown-fmt", "{}"));
    }
}

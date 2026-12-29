package com.opspilot.service;

import com.opspilot.alert.entity.OpsApiAudit;
import com.opspilot.alert.entity.OpsApiKey;
import com.opspilot.alert.mapper.OpsApiAuditMapper;
import com.opspilot.alert.mapper.OpsApiKeyMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.controller.GenericIngestController;
import com.opspilot.security.ApiKeyAuthenticationFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApiKeyServiceTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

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
        assertEquals(0, views.get(0).dailyQuota());
        assertEquals(0L, views.get(0).todayCalls());
    }

    @Test
    void isQuotaExceededCoversBoundaries() {
        assertFalse(ApiKeyService.isQuotaExceeded(null, 999));
        assertFalse(ApiKeyService.isQuotaExceeded(0, 0));
        assertFalse(ApiKeyService.isQuotaExceeded(0, 999));
        assertFalse(ApiKeyService.isQuotaExceeded(-5, 10));
        assertFalse(ApiKeyService.isQuotaExceeded(2, 0));
        assertFalse(ApiKeyService.isQuotaExceeded(2, 1));
        assertTrue(ApiKeyService.isQuotaExceeded(2, 2));
        assertTrue(ApiKeyService.isQuotaExceeded(2, 5));
    }

    @Test
    void createAndUpdateQuotaValidateNegativeAndNonexistent() {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        when(keys.insert(any(OpsApiKey.class))).thenAnswer(inv -> {
            OpsApiKey e = inv.getArgument(0);
            e.setId(9L);
            return 1;
        });
        when(keys.updateDailyQuota(9L, 50)).thenReturn(1);
        when(keys.updateDailyQuota(999L, 50)).thenReturn(0);

        ApiKeyService svc = new ApiKeyService(keys, audits);
        assertThrows(BizException.class, () -> svc.createKey("bad", "VIEWER", -1));
        assertThrows(BizException.class, () -> svc.updateDailyQuota(9L, -3));
        assertThrows(BizException.class, () -> svc.updateDailyQuota(999L, 50));

        var created = svc.createKey("limited", "VIEWER", 2);
        assertEquals(2, created.dailyQuota());
        assertEquals(50, svc.updateDailyQuota(9L, 50));
        assertEquals(0, svc.createKey("unlimited", "VIEWER", null).dailyQuota());
    }

    @Test
    void listKeysAggregatesDailyQuotaAndTodayCalls() {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        OpsApiKey k1 = new OpsApiKey();
        k1.setId(1L);
        k1.setKeyName("limited-key");
        k1.setKeyPrefix("opk_11111111");
        k1.setRole("VIEWER");
        k1.setEnabled(1);
        k1.setDailyQuota(5);
        OpsApiKey k2 = new OpsApiKey();
        k2.setId(2L);
        k2.setKeyName("legacy-null-quota");
        k2.setKeyPrefix("opk_22222222");
        k2.setRole("ONCALL_SRE");
        k2.setEnabled(1);
        k2.setDailyQuota(null);
        when(keys.selectAllOrdered()).thenReturn(List.of(k1, k2));
        when(audits.selectUsageStats()).thenReturn(List.of(Map.of(
                "apiKeyId", 1L,
                "totalCalls", 10L,
                "errorCalls", 3L,
                "avgCostMs", 12.0,
                "todayCalls", 4L
        )));

        var views = new ApiKeyService(keys, audits).listKeys();
        assertEquals(2, views.size());
        assertEquals(5, views.get(0).dailyQuota());
        assertEquals(4L, views.get(0).todayCalls());
        assertEquals(0, views.get(1).dailyQuota());
        assertEquals(0L, views.get(1).todayCalls());
    }

    @Test
    void filterBlocksOverQuotaWith429AndAuditsWithoutSecurityContext() throws Exception {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        OpsApiKey key = new OpsApiKey();
        key.setId(11L);
        key.setKeyName("demo-cap");
        key.setRole("VIEWER");
        key.setEnabled(1);
        key.setDailyQuota(2);
        when(keys.selectEnabledByHash(anyString())).thenReturn(key);
        when(audits.countTodayCalls(11L)).thenReturn(2L);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/tickets");
        req.addHeader("X-OpsPilot-Api-Key", "opk_test_cap");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        new ApiKeyAuthenticationFilter(keys, audits).doFilter(req, resp, chain);

        assertEquals(429, resp.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(chain, never()).doFilter(any(), any());
        assertTrue(resp.getContentAsString().contains("今日调用配额已用完"));
        assertFalse(resp.getContentAsString().contains("opk_test_cap"));

        ArgumentCaptor<OpsApiAudit> captor = ArgumentCaptor.forClass(OpsApiAudit.class);
        verify(audits).insert(captor.capture());
        assertEquals(429, captor.getValue().getStatusCode());
        assertEquals(11L, captor.getValue().getApiKeyId());
    }

    @Test
    void filterSkipsQuotaQueryWhenUnlimitedAndFailsOpenOnCountError() throws Exception {
        OpsApiKeyMapper keys = mock(OpsApiKeyMapper.class);
        OpsApiAuditMapper audits = mock(OpsApiAuditMapper.class);
        OpsApiKey unlimited = new OpsApiKey();
        unlimited.setId(12L);
        unlimited.setKeyName("unlimited");
        unlimited.setRole("VIEWER");
        unlimited.setDailyQuota(0);
        when(keys.selectEnabledByHash(ApiKeyAuthenticationFilter.sha256("opk_unlim"))).thenReturn(unlimited);

        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/tickets");
        req1.addHeader("X-OpsPilot-Api-Key", "opk_unlim");
        MockHttpServletResponse resp1 = new MockHttpServletResponse();
        FilterChain chain1 = mock(FilterChain.class);
        new ApiKeyAuthenticationFilter(keys, audits).doFilter(req1, resp1, chain1);
        verify(audits, never()).countTodayCalls(anyLong());
        verify(chain1).doFilter(req1, resp1);

        SecurityContextHolder.clearContext();
        OpsApiKey limited = new OpsApiKey();
        limited.setId(13L);
        limited.setKeyName("flaky-db");
        limited.setRole("VIEWER");
        limited.setDailyQuota(1);
        when(keys.selectEnabledByHash(ApiKeyAuthenticationFilter.sha256("opk_flaky"))).thenReturn(limited);
        when(audits.countTodayCalls(13L)).thenThrow(new RuntimeException("db timeout"));

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/tickets");
        req2.addHeader("X-OpsPilot-Api-Key", "opk_flaky");
        MockHttpServletResponse resp2 = new MockHttpServletResponse();
        FilterChain chain2 = mock(FilterChain.class);
        new ApiKeyAuthenticationFilter(keys, audits).doFilter(req2, resp2, chain2);
        verify(chain2).doFilter(req2, resp2);
        verify(audits, times(2)).insert(any(OpsApiAudit.class));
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

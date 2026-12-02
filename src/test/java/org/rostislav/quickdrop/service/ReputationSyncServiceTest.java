package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.ApplicationSettingsEntity;
import org.rostislav.quickdrop.model.EventType;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.rostislav.quickdrop.service.AbstractHashFeedProvider.RefreshOutcome;

class ReputationSyncServiceTest {

    private PhishingArmyProvider provider;
    private UrlhausProvider urlhausProvider;
    private NetApiProvider netApiProvider;
    private ApplicationSettingsService applicationSettingsService;
    private AnalyticsService analyticsService;
    private ReputationSyncService syncService;

    @BeforeEach
    void setUp() {
        provider = mock(PhishingArmyProvider.class);
        urlhausProvider = mock(UrlhausProvider.class);
        netApiProvider = mock(NetApiProvider.class);
        applicationSettingsService = mock(ApplicationSettingsService.class);
        analyticsService = mock(AnalyticsService.class);
        syncService = new ReputationSyncService(applicationSettingsService, provider,
                urlhausProvider, netApiProvider, analyticsService);
    }

    @AfterEach
    void tearDown() {
        syncService.shutdown();
    }

    @Test
    void updatedFeedIsRecordedWithProviderAndEntryCount() {
        when(provider.refresh()).thenReturn(RefreshOutcome.updated(156264));

        syncService.refreshAndLog("Phishing Army", provider);

        verify(analyticsService).logEvent(eq(EventType.REPUTATION_FEED_UPDATED), isNull(), isNull(),
                eq("Phishing Army: 156,264 entries"));
    }

    @Test
    void enabledNetApiFeedIsLoadedOnSettingsChange() {
        when(applicationSettingsService.isReputationNetApiEnabled()).thenReturn(true);
        when(netApiProvider.isLoaded()).thenReturn(false);
        when(netApiProvider.refresh()).thenReturn(RefreshOutcome.updated(284855));

        syncService.onSettingsChanged(new SettingsChangedEvent(new ApplicationSettingsEntity()));

        verify(analyticsService, timeout(5000)).logEvent(eq(EventType.REPUTATION_FEED_UPDATED), isNull(), isNull(),
                eq("NetAPI: 284,855 entries"));
        verify(provider, never()).refresh();
    }

    @Test
    void failedRefreshIsRecordedWithReason() {
        when(provider.refresh()).thenReturn(RefreshOutcome.failed("HTTP 503"));

        syncService.refreshAndLog("URLhaus", provider);

        verify(analyticsService).logEvent(eq(EventType.REPUTATION_FEED_FAILED), isNull(), isNull(),
                eq("URLhaus: HTTP 503"));
    }

    /**
     * A 304 or an interval-floor skip happens on most scheduler ticks; recording those would
     * bury every other event in the activity log.
     */
    @Test
    void unchangedAndSkippedRefreshesAreNotRecorded() {
        when(provider.refresh()).thenReturn(RefreshOutcome.unchanged(), RefreshOutcome.skipped());

        syncService.refreshAndLog("Phishing Army", provider);
        syncService.refreshAndLog("Phishing Army", provider);

        verify(analyticsService, never()).logEvent(any(), any(), any(), any());
    }

    @Test
    void loggingFailureDoesNotEscapeToTheScheduler() {
        when(provider.refresh()).thenReturn(RefreshOutcome.updated(10));
        doThrow(new RuntimeException("db down"))
                .when(analyticsService).logEvent(any(), any(), any(), any());

        syncService.refreshAndLog("Phishing Army", provider);
    }

    @Test
    void urlhausFeedIsNotLoadedWhenProviderIsDisabledWithoutAuthKey() {
        when(applicationSettingsService.isReputationUrlhausEnabled()).thenReturn(true);
        when(urlhausProvider.isEnabled()).thenReturn(false);

        syncService.onSettingsChanged(new SettingsChangedEvent(new ApplicationSettingsEntity()));

        verify(urlhausProvider, never()).refresh();
    }

    @Test
    void enabledUrlhausFeedIsLoadedOnSettingsChange() {
        when(urlhausProvider.isEnabled()).thenReturn(true);
        when(urlhausProvider.isLoaded()).thenReturn(false);
        when(urlhausProvider.refresh()).thenReturn(RefreshOutcome.updated(4200));

        syncService.onSettingsChanged(new SettingsChangedEvent(new ApplicationSettingsEntity()));

        verify(analyticsService, timeout(5000)).logEvent(eq(EventType.REPUTATION_FEED_UPDATED), isNull(), isNull(),
                eq("URLhaus: 4,200 entries"));
    }
}

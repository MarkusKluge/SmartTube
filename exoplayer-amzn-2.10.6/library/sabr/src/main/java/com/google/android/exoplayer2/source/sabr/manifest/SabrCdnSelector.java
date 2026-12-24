package com.google.android.exoplayer2.source.sabr.manifest;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.android.exoplayer2.source.sabr.GoogleVideoHosts;

import java.util.ArrayList;
import java.util.List;

/**
 * Selects the host of a signed SABR URL: the one given, then the fallback host the YouTube app switches to
 * (see GoogleVideoHosts#toFallbackUrl). The fallback host first when the given one's network just sent the last streams to the
 * fallback's (see preferRedirectEnd). Never the redirector: SABR requests are POSTs, which a redirect turns into GETs.
 */
public final class SabrCdnSelector {
    /**
     * ISP-hosted cache networks (Google Global Cache) that are only used when nothing else is left.
     * The Deutsche Telekom node regularly stalls on uncached ranges or refuses connections, while the
     * equivalent Google networks advertised next to it work. Trying it first costs a timeout after
     * every app start.
     */
    private static final String[] DEPRIORITIZED_NETWORK_PREFIXES = {
            "sn-bvvbaxivnuxqqu5b-" // Deutsche Telekom (AS3320)
    };
    private final List<String> candidateUrls = new ArrayList<>();
    private int selectedIndex;

    public SabrCdnSelector(@Nullable String initialUrl) {
        if (initialUrl == null) {
            return;
        }

        candidateUrls.add(initialUrl);

        String fallbackUrl = GoogleVideoHosts.toFallbackUrl(initialUrl);

        if (fallbackUrl != null) {
            candidateUrls.add(fallbackUrl);
        }

        moveDeprioritizedNetworksLast();
        preferRedirectEnd();
        skipFailedNetworks();
    }

    /** For logs: how many equivalent networks this selector can still fall back to. */
    public synchronized int getRemainingCandidates() {
        return Math.max(0, candidateUrls.size() - selectedIndex - 1);
    }

    /** True when the failed url is on a network this selector doesn't know (e.g. a SabrRedirect target). */
    public synchronized boolean isUnknownHost(@Nullable String url) {
        return GoogleVideoHosts.getHost(url) != null && findCandidateIndex(url) < 0;
    }

    /**
     * The url to use instead of the given googlevideo url: the same url on its fallback host when
     * its own network failed recently. Returns the url unchanged otherwise.
     * Also used by the DASH data source, so both formats share the failed networks.
     */
    public static String getHealthyUrl(String url) {
        String healthyUrl = new SabrCdnSelector(url).getCurrentUrl();
        return healthyUrl != null ? healthyUrl : url;
    }

    /** True when the network of this googlevideo url failed (or was too slow) recently. */
    public static boolean isFailedUrl(@Nullable String url) {
        return GoogleVideoHosts.isNetworkFailed(url);
    }

    /** Remember that the network of this googlevideo url doesn't answer. */
    public static void markFailedUrl(@Nullable String url) {
        GoogleVideoHosts.markNetworkFailed(url);
    }

    private void moveDeprioritizedNetworksLast() {
        List<String> deprioritized = new ArrayList<>();

        for (String url : candidateUrls) {
            if (isDeprioritized(GoogleVideoHosts.getNetwork(GoogleVideoHosts.getHost(url)))) {
                deprioritized.add(url);
            }
        }

        // Keep the original url if every candidate is deprioritized
        if (deprioritized.isEmpty() || deprioritized.size() == candidateUrls.size()) {
            return;
        }

        candidateUrls.removeAll(deprioritized);
        candidateUrls.addAll(deprioritized);
    }

    @VisibleForTesting
    static boolean isDeprioritized(@Nullable String network) {
        if (network == null) {
            return false;
        }

        for (String prefix : DEPRIORITIZED_NETWORK_PREFIXES) {
            if (network.startsWith(prefix)) {
                return true;
            }
        }

        return false;
    }

    /**
     * The first host's network sent the last streams elsewhere (a SABR redirect, see GoogleVideoHosts#markNetworkRedirected), and where
     * they ended up is this URL's other host's network: that host is asked first, and the first one is what it falls back to.
     * WE0VWJ64: 35 of 72 starts had each init request answered with a redirect, one to three in a row, a median 0.77 s more a start,
     * and the next video asked the network that had just redirected again ("network redirected 2 s ago"). Only a host the signed URL
     * names can be asked ahead of a redirect: where the streams ended up on another network, nothing changes.
     */
    private void preferRedirectEnd() {
        if (candidateUrls.size() != 2) {
            return;
        }

        String firstUrl = candidateUrls.get(0);
        String otherUrl = candidateUrls.get(1);
        GoogleVideoHosts.Redirected redirected = GoogleVideoHosts.getRedirectEnd(firstUrl);

        if (redirected == null || !redirected.network.equals(GoogleVideoHosts.getNetwork(GoogleVideoHosts.getHost(otherUrl)))
                || GoogleVideoHosts.isNetworkFailed(otherUrl) || isDeprioritized(redirected.network)) {
            return;
        }

        candidateUrls.set(0, otherUrl);
        candidateUrls.set(1, firstUrl);
        // Told with the stream's first request (e.g. the app's record of a video start)
        GoogleVideoHosts.onRedirectFollowed(otherUrl, redirected);
    }

    public synchronized @Nullable String getCurrentUrl() {
        return candidateUrls.isEmpty() ? null : candidateUrls.get(selectedIndex);
    }

    /**
     * Advances after a failure on the current network. If another track already
     * advanced, a stale failure from an earlier network remains retryable.
     */
    public synchronized boolean maybeAdvance(@Nullable String failedUrl) {
        int failedIndex = findCandidateIndex(failedUrl);

        if (failedIndex < 0 || failedIndex > selectedIndex) {
            return false;
        }

        if (failedIndex < selectedIndex) {
            return true;
        }

        GoogleVideoHosts.markNetworkFailed(failedUrl);

        if (selectedIndex + 1 >= candidateUrls.size()) {
            // The last one failed too: with every host failed, the next selection starts again from the first (see
            // skipFailedNetworks). Before, the first stayed skipped for half an hour, and the next playbacks went to the one that
            // failed last (AWHPECZK).
            forgetFailuresIfAllFailed();
            return false;
        }

        selectedIndex++;
        return true;
    }

    private void skipFailedNetworks() {
        // Every host failed lately (e.g. the DASH requests' marks): the first one again
        if (forgetFailuresIfAllFailed()) {
            return;
        }

        // Keep the last candidate as a fallback even if it failed too.
        while (selectedIndex + 1 < candidateUrls.size()
                && GoogleVideoHosts.isNetworkFailed(candidateUrls.get(selectedIndex))) {
            selectedIndex++;
        }
    }

    /**
     * @return whether every host had failed: none is skipped then
     */
    private boolean forgetFailuresIfAllFailed() {
        for (String url : candidateUrls) {
            if (!GoogleVideoHosts.isNetworkFailed(url)) {
                return false;
            }
        }

        for (String url : candidateUrls) {
            GoogleVideoHosts.clearNetworkFailed(url);
        }

        return true;
    }

    private int findCandidateIndex(@Nullable String url) {
        String failedHost = GoogleVideoHosts.getHost(url);

        if (failedHost == null) {
            return -1;
        }

        for (int i = 0; i < candidateUrls.size(); i++) {
            String candidateHost = GoogleVideoHosts.getHost(candidateUrls.get(i));

            if (candidateHost != null && candidateHost.equalsIgnoreCase(failedHost)) {
                return i;
            }
        }

        return -1;
    }
}

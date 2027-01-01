package com.dodamdodam.backend.conversation.api;

import java.util.ArrayList;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class VoiceTurnJsonRequestTests {

    @Test
    void appliesTheMostSpecificMatchingRangeRegardlessOfOrderOrHeaderLines() {
        // 0은 실제 응답과 불일치, 1~6은 UTF-8 JSON을 지정하는 구체성 순서다.
        var offers = new ArrayList<Offer>();
        for (var weight : new String[] {"0", "0.5", "1"}) {
            offers.add(new Offer("*/*", 1, weight));
            offers.add(new Offer("*/*;charset=UTF-8", 2, weight));
            offers.add(new Offer("application/*", 3, weight));
            offers.add(new Offer("application/*;charset=UTF-8", 4, weight));
            offers.add(new Offer("application/json", 5, weight));
            offers.add(new Offer("Application/JSON;CHARSET=\"utf-8\"", 6, weight));
            offers.add(new Offer("application/json;profile=\"urn:x,y\"", 0, weight));
            offers.add(new Offer("application/json;charset=UTF-8;version=2", 0, weight));
            offers.add(new Offer("application/*;level=1", 0, weight));
            offers.add(new Offer("*/*;profile=v2", 0, weight));
            offers.add(new Offer("application/json;charset=UTF-16", 0, weight));
            offers.add(new Offer("application/*+json", 0, weight));
            offers.add(new Offer("text/plain", 0, weight));
        }
        for (var first : offers) {
            for (var second : offers) {
                boolean allowed = first.allowsOver(second) || second.allowsOver(first);
                assertNegotiation(allowed, first.header() + ", " + second.header());
                assertNegotiation(allowed, first.header(), second.header());
            }
        }
    }

    private record Offer(String type, int rank, String weight) {
        String header() {
            return type + ";q=" + weight;
        }

        boolean allowsOver(Offer other) {
            return rank > 0 && rank >= other.rank && !weight.equals("0");
        }
    }

    private void assertNegotiation(boolean allowed, String... headers) {
        var request = new MockHttpServletRequest();
        for (var header : headers) {
            request.addHeader(HttpHeaders.ACCEPT, header);
        }
        var result = VoiceTurnJsonRequest.negotiate(request);
        assertThat(result != null).as("Accept %s", String.join(" / ", headers)).isEqualTo(allowed);
        if (allowed) {
            assertThat(result.getHeader("accept")).isEqualTo("application/json");
            assertThat(Collections.list(result.getHeaders(HttpHeaders.ACCEPT))).containsExactly("application/json");
        }
    }
}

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
            offers.add(new Offer("application/json;charset=\"UTF\\-8\"", 6, weight));
            offers.add(new Offer("application/json;charset='UTF-8'", 0, weight));
            offers.add(new Offer("application/json;profile=\"urn:x,y\"", 0, weight));
            offers.add(new Offer("application/json;charset=UTF-8;version=2", 0, weight));
            offers.add(new Offer("application/*;level=1", 0, weight));
            offers.add(new Offer("*/*;profile=v2", 0, weight));
            offers.add(new Offer("application/json;charset=UTF-16", 0, weight));
            offers.add(new Offer("application/json;CHARSET=\"UTF-7\"", 0, weight));
            offers.add(new Offer("text/plain;charset=ISO-8859-10", 0, weight));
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

    @Test
    void ignoresOnlyUnsupportedCharsetsWithoutRelaxingHeaderValidation() {
        var unknown = "application/json;charset=x-unknown";
        assertNegotiation(true, unknown + ";profile=\"x,y\", application/json;q=0.5");
        assertNegotiation(true, "application/json;charset=\"UTF\\-7\", application/json;q=0.5");
        assertNegotiation(true, "text/plain;charset=not!known", "application/json");
        assertNegotiation(false, "text/plain;charset=not!known, application/json;charset=\"UTF\\-8\";q=0, */*");
        // 작은따옴표는 토큰의 일부이므로 UTF-8에 대한 제외 범위로 적용하지 않는다.
        assertNegotiation(true, "application/json;charset='UTF-8';q=0, */*");
        assertNegotiation(true, "application/json;charset='UTF-8';q=0, */*, text/plain;charset=x-unknown");
        assertNegotiation(false, "application/json;charset='UTF-8';q=1, application/json;q=0");
        assertNegotiation(false, "application/json;charset=\"'UTF-8'\";q=1", "application/json;q=0");
        assertNegotiation(false, "text/plain;charset=\"UTF\\\\-7\", application/json");
        assertNegotiation(false, "text/plain;charset=\"\", application/json");
        assertNegotiation(false, "text/plain;charset=bad/name, application/json");
        assertNegotiation(false, unknown + ";q=1e0, application/json");
        assertNegotiation(false, unknown + ";q=0;q=1, application/json");
        assertNegotiation(false, unknown + ";broken, application/json");
        assertNegotiation(false, unknown + ";charset=UTF-8, application/json");
        assertNegotiation(false, "text/plain;charset=\"bad name\", application/json");
        assertNegotiation(true, "text/plain;profile=\"a\\\",;charset=utf-8,$1\"; charset=\"x-unknown\", application/json");
        assertNegotiation(false, "text/plain; charset = \"x-unknown\"", "application/json");
        assertNegotiation(false, "application/json; q = 1");
        assertNegotiation(false, "text/plain;foo= bar", "application/json");
        assertNegotiation(true, "text/plain;foo=\"a = b; charset = x\"", "application/json;\tq=1");
        assertNegotiation(false, unknown + ";profile=\"unterminated\\\"", "application/json");

        // 지원하지 않는 범위도 여러 Accept 헤더를 합한 50개 제한에 포함한다.
        assertNegotiation(true, (unknown + ",").repeat(49), "application/json");
        assertNegotiation(false, (unknown + ",").repeat(50), "application/json");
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

package kusitms.spin.tikitak.service.place;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import kusitms.spin.tikitak.global.config.KakaoMapProperties;
import kusitms.spin.tikitak.global.exception.BusinessException;
import kusitms.spin.tikitak.global.exception.ErrorCode;
import kusitms.spin.tikitak.service.place.dto.PlaceSearchResponseDTO;
import kusitms.spin.tikitak.support.UnitTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlaceServiceTest extends UnitTest {

	private static final String API_KEY = "test-rest-api-key";
	private static final String SUCCESS_BODY = """
			{
			"meta": {"total_count": 2, "pageable_count": 2, "is_end": true},
			"documents": [
				{
				"id": "123",
				"place_name": "카페 티키탁",
				"category_name": "음식점 > 카페",
				"address_name": "서울 성동구 성수동1가 1",
				"road_address_name": "서울 성동구 왕십리로 1",
				"x": "127.0445",
				"y": "37.5445",
				"distance": "120"
				}
			]
			}
			""";

	private HttpServer server;
	private final AtomicReference<String> receivedMethod = new AtomicReference<>();
	private final AtomicReference<String> receivedPath = new AtomicReference<>();
	private final AtomicReference<String> receivedRawQuery = new AtomicReference<>();
	private final AtomicReference<String> receivedAuthorization = new AtomicReference<>();
	private volatile int responseStatus = 200;
	private volatile String responseBody = SUCCESS_BODY;

	@BeforeEach
	void setUp() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/", exchange -> {
			receivedMethod.set(exchange.getRequestMethod());
			receivedPath.set(exchange.getRequestURI().getPath());
			receivedRawQuery.set(exchange.getRequestURI().getRawQuery());
			receivedAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
			byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
			exchange.sendResponseHeaders(responseStatus, body.length);
			try (OutputStream os = exchange.getResponseBody()) {
				os.write(body);
			}
		});
		server.start();
	}

	@AfterEach
	void tearDown() {
		server.stop(0);
	}

	private PlaceService placeService() {
		return placeService("http://127.0.0.1:" + server.getAddress().getPort());
	}

	private PlaceService placeService(String baseUrl) {
		return new PlaceService(new KakaoMapProperties(API_KEY, baseUrl), new ObjectMapper());
	}

	@Test
	void baseUrl에_키워드_검색_경로와_쿼리_파라미터_인증_헤더를_붙여_요청하고_응답을_매핑한다() {
		PlaceSearchResponseDTO.PlaceSearchResult result = placeService()
				.searchPlaces("성수 카페", "127.0445", "37.5445", 500, 2, 10);

		assertThat(receivedMethod.get()).isEqualTo("GET");
		assertThat(receivedPath.get()).isEqualTo("/v2/local/search/keyword.json");
		assertThat(parseQuery(receivedRawQuery.get())).containsExactly(
				Map.entry("query", "성수 카페"),
				Map.entry("x", "127.0445"),
				Map.entry("y", "37.5445"),
				Map.entry("radius", "500"),
				Map.entry("page", "2"),
				Map.entry("size", "10"));
		assertThat(receivedAuthorization.get()).isEqualTo("KakaoAK " + API_KEY);

		assertThat(result.getMeta().getTotalCount()).isEqualTo(2);
		assertThat(result.getMeta().isEnd()).isTrue();
		assertThat(result.getPlaces()).hasSize(1);
		PlaceSearchResponseDTO.Place place = result.getPlaces().get(0);
		assertThat(place.getKakaoPlaceId()).isEqualTo("123");
		assertThat(place.getName()).isEqualTo("카페 티키탁");
		assertThat(place.getCategory()).isEqualTo("음식점 > 카페");
		assertThat(place.getAddress()).isEqualTo("서울 성동구 성수동1가 1");
		assertThat(place.getRoadAddress()).isEqualTo("서울 성동구 왕십리로 1");
		assertThat(place.getLatitude()).isEqualTo(37.5445);
		assertThat(place.getLongitude()).isEqualTo(127.0445);
		assertThat(place.getDistance()).isEqualTo("120");
	}

	@Test
	void 선택_파라미터가_없으면_query만_보낸다() {
		placeService().searchPlaces("성수 카페", null, null, null, null, null);

		assertThat(receivedPath.get()).isEqualTo("/v2/local/search/keyword.json");
		assertThat(parseQuery(receivedRawQuery.get())).containsExactly(Map.entry("query", "성수 카페"));
	}

	@Test
	void baseUrl_끝의_슬래시는_빼고_경로를_붙인다() {
		placeService("http://127.0.0.1:" + server.getAddress().getPort() + "//")
				.searchPlaces("성수 카페", null, null, null, null, null);

		assertThat(receivedPath.get()).isEqualTo("/v2/local/search/keyword.json");
	}

	@Test
	void 응답이_2xx가_아니면_PLACE001을_던진다() {
		responseStatus = 500;
		responseBody = "{\"errorType\":\"InternalError\"}";

		assertThatThrownBy(() -> placeService().searchPlaces("성수 카페", null, null, null, null, null))
				.isInstanceOf(BusinessException.class)
				.extracting(e -> ((BusinessException) e).getErrorCode())
				.isEqualTo(ErrorCode.PLACE001);
	}

	private static Map<String, String> parseQuery(String rawQuery) {
		Map<String, String> params = new LinkedHashMap<>();
		for (String pair : rawQuery.split("&")) {
			int idx = pair.indexOf('=');
			params.put(
					URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
					URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
		}
		return params;
	}
}

package spike.quarkus;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
public class CryptoResourceTest {

    @Test
    void ping() {
        given().when().get("/crypto/ping").then().statusCode(200).body("pong", is(true));
    }

    @Test
    void roundtripUnicode() {
        String text = "é à ü – 🔐 日本語";
        given().queryParam("text", text)
                .when().get("/crypto/roundtrip")
                .then().statusCode(200)
                .body("plaintext", is(text))
                .body("match", is(true))
                .body("cipher_length", greaterThan(0));
    }

    @Test
    void benchSmall() {
        given().queryParam("n", 20).queryParam("warmup", 5)
                .when().get("/crypto/bench")
                .then().statusCode(200)
                .body("n", is(20))
                .body("ms_per_roundtrip", greaterThan(0f));
    }

    @Test
    void info() {
        given().when().get("/crypto/info").then().statusCode(200).body("wasm_init_ms", greaterThan(-1));
    }
}

package spike.quarkus.olm;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasLength;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
public class OlmResourceTest {

    @Test
    void machineExposeSesClesEtSesRequetes() {
        given().queryParam("user", "@alice:example.org").queryParam("device", "ALICE1")
                .when().get("/olm/machine")
                .then().statusCode(200)
                .body("ed25519", hasLength(43))
                .body("curve25519", hasLength(43))
                .body("outgoing_requests", greaterThanOrEqualTo(1));
    }

    @Test
    void deuxMachinesOntDesClesDifferentes() {
        String k1 = given().queryParam("device", "D1").when().get("/olm/machine").then().statusCode(200).extract().path("curve25519");
        given().queryParam("device", "D2").when().get("/olm/machine").then().statusCode(200).body("curve25519", not(is(k1)));
    }

    @Test
    void identifiantInvalide() {
        given().queryParam("user", "pas-un-user").when().get("/olm/machine").then().statusCode(400);
    }

    @Test
    void benchPetit() {
        given().queryParam("n", 5).queryParam("warmup", 2)
                .when().get("/olm/bench")
                .then().statusCode(200)
                .body("n", is(5))
                .body("ms_per_machine", greaterThan(0f));
    }
    @Test
    void conversationsPetit() {
        given().queryParam("n", 3).queryParam("messages", 4).queryParam("warmup", 1)
                .when().get("/olm/conversations")
                .then().statusCode(200)
                .body("n", is(3))
                .body("ms_per_conversation", greaterThan(0f));
    }

    @Test
    void partageDeClePetit() {
        given().queryParam("devices", 5).queryParam("runs", 3).queryParam("warmup", 1)
                .when().get("/olm/fanout")
                .then().statusCode(200)
                .body("devices", is(5))
                .body("ms_per_device", greaterThan(0f));
    }
}

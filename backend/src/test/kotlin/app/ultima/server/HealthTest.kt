package app.ultima.server
import io.ktor.server.testing.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlin.test.*
class HealthTest {
 @Test fun healthUsesVersionedContract() = testApplication {
  application { foundation() }
  val response = client.get("/health")
  assertEquals(HttpStatusCode.OK, response.status)
  assertTrue(response.bodyAsText().contains("ok"))
 }
 @Test fun domainRoutesAreNotExposedBeforeAuthenticationExists() = testApplication {
  application { foundation() }
  assertEquals(HttpStatusCode.NotFound, client.get("/tasks").status)
 }
}

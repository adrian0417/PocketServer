package es.redmidrive.app
import org.junit.Assert.*
import org.junit.Test
class BrandTest {
 @Test fun brandAndAliases() {
  assertEquals("PocketServer", Brand.NAME)
  assertEquals("NestStore", Brand.DEFAULT_SERVICE_NAME)
  assertEquals("_neststore._tcp.", DiscoveryLogic.SERVICE_TYPE)
  assertEquals("_redmidrive._tcp.", DiscoveryLogic.LEGACY_SERVICE_TYPE)
  // Servidor 1.22.0 (service=neststore) y pre-rebrand (redmi-drive).
  assertEquals(DiscoveryLogic.IdentityDecision.ACCEPT, DiscoveryLogic.identityDecision(DiscoveryLogic.Health("neststore","id","1.22.0"),"id"))
  assertEquals(DiscoveryLogic.IdentityDecision.ACCEPT, DiscoveryLogic.identityDecision(DiscoveryLogic.Health("redmi-drive","id","1.21.0"),"id"))
  // Servidor 1.22.1+: wire legacy permanente + service_name actual.
  val wire = DiscoveryLogic.Health("redmi-drive","id","1.22.1", serviceName="neststore", legacyService="redmi-drive")
  assertEquals(DiscoveryLogic.IdentityDecision.ACCEPT, DiscoveryLogic.identityDecision(wire,"id"))
  assertTrue(wire.isRecognizedService)
  // Futuro: aunque service cambie, service_name reconocido basta.
  assertEquals(DiscoveryLogic.IdentityDecision.ACCEPT, DiscoveryLogic.identityDecision(DiscoveryLogic.Health("otro","id","9.9", serviceName="neststore"),"id"))
  // Sin ningún nombre reconocido se rechaza antes de credencial.
  assertEquals(DiscoveryLogic.IdentityDecision.REJECT_SERVICE, DiscoveryLogic.identityDecision(DiscoveryLogic.Health("otro","id","9.9", serviceName="otro2"),"id"))
 }
}

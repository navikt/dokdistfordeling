package no.nav.dokdistfordeling.itest;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import jakarta.jms.JMSException;
import jakarta.jms.Queue;
import jakarta.jms.TextMessage;
import jakarta.persistence.EntityManager;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Unmarshaller;
import no.nav.dokdistfordeling.dokdistdb.domain.DistribuerJournalpostInfo;
import no.nav.dokdistfordeling.dokdistdb.repository.DistribuerJournalpostInfoRepository;
import no.nav.dokdistfordeling.exception.technical.FailedBucketUploadTechnicalException;
import no.nav.dokdistfordeling.itest.config.Qdist012TestConfig;
import no.nav.dokdistfordeling.storage.BucketStorage;
import no.nav.dokdistfordeling.storage.DokdistDokument;
import no.nav.dokdistfordeling.storage.JsonSerializer;
import no.nav.meldinger.virksomhet.dokdistfordeling.qdist008.in.DistribuerForsendelse;
import org.apache.commons.io.IOUtils;
import org.apache.http.HttpHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.wiremock.spring.EnableWireMock;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.exactly;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.stubFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.verify;
import static java.nio.charset.StandardCharsets.UTF_8;
import static no.nav.dokdistfordeling.constants.Constants.CALL_ID;
import static org.apache.http.HttpHeaders.CONTENT_TYPE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.springframework.http.HttpStatus.OK;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;
import static org.springframework.http.MediaType.APPLICATION_PDF_VALUE;

@EnableAutoConfiguration
@SpringBootTest(classes = {Qdist012TestConfig.class},
		webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnableWireMock
@AutoConfigureTestDatabase
@ActiveProfiles("itest")
public class Qdist012IT {

	private static final byte[] TEST_FILE_BYTES1 = "TestThis1".getBytes();
	private static final byte[] TEST_FILE_BYTES2 = "TestThis2".getBytes();
	private static final byte[] TEST_FILE_BYTES3 = "TestThis3".getBytes();
	private static final String BESTILLINGS_ID = "4a7d638a-6a63-11e9-a923-1681be663d3e";
	private static final String BESTILLINGS_ID_ATTRIBUTE = "bestillingsId";
	private static final String JOURNALPOST_ID = "1234";
	private static final String JOURNALPOST_ID_ATTRIBUTE = "journalpostId";
	private static final String SAF_GRAPHQL_URL = "/saf/graphql";
	private static final String SAF_HENTDOKUMENT_URL = "/saf/rest/hentdokument";
	private static final String SAF_HENT_DOKUMENT_SLADDET = SAF_HENTDOKUMENT_URL + "/" + JOURNALPOST_ID + "/arkivDokumentInfoIdVedlegg/SLADDET";
	private static final String SAF_HENT_DOKUMENT_ARKIV = SAF_HENTDOKUMENT_URL + "/" + JOURNALPOST_ID + "/arkivDokumentInfoIdHoveddok/ARKIV";

	@Autowired
	private JmsTemplate jmsTemplate;

	@Autowired
	private EntityManager entityManager;

	@Autowired
	private TransactionTemplate transactionTemplate;

	@Autowired
	private Queue qdist008;

	@Autowired
	private Queue qdist012FunksjonellFeil;

	@Autowired
	private Queue qdist012;

	@Autowired
	private Queue qdist012Bq;

	@Autowired
	private BucketStorage bucketStorage;

	@Autowired
	private DistribuerJournalpostInfoRepository distribuerJournalpostInfoRepository;

	@Autowired
	protected CircuitBreakerRegistry circuitBreakerRegistry;

	@Autowired
	protected RetryRegistry retryRegistry;

	@BeforeEach
	public void setupBefore() {
		circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);

		stubNaisTexasToken();
		Mockito.reset(bucketStorage);

		transactionTemplate.executeWithoutResult(_ -> {
			entityManager.createQuery("delete from DistribuerJournalpostInfo")
					.executeUpdate();
		});
	}

	@Test
	public void happyPath() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.OK.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)
				.withBodyFile("saf/safGraphQlResponse-happy.json")));
		stubFor(get(SAF_HENT_DOKUMENT_ARKIV).willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(TEST_FILE_BYTES1)));
		stubFor(get(SAF_HENT_DOKUMENT_SLADDET).willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(TEST_FILE_BYTES2)));

		ArgumentCaptor<String> argCaptorDokdistDokument = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<String> argCaptorDokumentObjektReferanse = ArgumentCaptor.forClass(String.class);

		final String callId = UUID.randomUUID().toString();
		sendStringMessageWithHeaders(qdist012, classpathToString("qdist012/qdist012-happy.xml"), callId);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist008);
			assertEquals(callId, responseTextMessage.getStringProperty(CALL_ID));
			String response = responseTextMessage.getText();
			assertNotNull(response);

			//Alle felter bortsett fra objektreferanse verifiseres her
			String cleanedResponse = replaceUuidBetween(response, "dokumentObjektReferanse", "<dokumentObjektReferanse>", "</dokumentObjektReferanse>");
			assertThat(cleanedResponse).isEqualToIgnoringWhitespace(classpathToString("qdist008/distribuerforsendelse_example_happypath.xml"));

			//verifiser at riktige objekt lagres til bucket
			DistribuerForsendelse unmarshaledResponse = unmarshalDistribuerForsendelseFromXmlString(response);
			Mockito.verify(bucketStorage, times(2))
					.upload(argCaptorDokumentObjektReferanse.capture(), argCaptorDokdistDokument.capture(), eq(BESTILLINGS_ID));

			DokdistDokument dokdistDokument1 = JsonSerializer.deserialize(argCaptorDokdistDokument.getAllValues()
					.get(0), DokdistDokument.class);
			DokdistDokument dokdistDokument2 = JsonSerializer.deserialize(argCaptorDokdistDokument.getAllValues()
					.get(1), DokdistDokument.class);
			assertEquals(new String(TEST_FILE_BYTES1), new String(dokdistDokument1.getPdf()));
			assertEquals(new String(TEST_FILE_BYTES2), new String(dokdistDokument2.getPdf()));

			//objektreferanse verifiseres her
			assertEquals(argCaptorDokumentObjektReferanse.getAllValues().get(0), unmarshaledResponse.getDistribusjonbestilling()
					.getDokumenter()
					.get(0)
					.getDokumentObjektReferanse());
			assertEquals(argCaptorDokumentObjektReferanse.getAllValues().get(1), unmarshaledResponse.getDistribusjonbestilling()
					.getDokumenter()
					.get(1)
					.getDokumentObjektReferanse());
		});
	}

	@Test
	public void happyPathWithMissingVedlegg() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.OK.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)
				.withBodyFile("saf/safGraphQlResponse-happyMedVedlegg.json")));
		stubFor(get(SAF_HENT_DOKUMENT_ARKIV).willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(TEST_FILE_BYTES1)));
		stubFor(get(SAF_HENT_DOKUMENT_SLADDET).willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(TEST_FILE_BYTES2)));
		stubFor(get(SAF_HENTDOKUMENT_URL + "/" + JOURNALPOST_ID + "/arkivDokumentInfoIdVedlegg2/ARKIV").willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(TEST_FILE_BYTES3)));

		ArgumentCaptor<String> argCaptorDokdistDokument = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<String> argCaptorDokumentObjektReferanse = ArgumentCaptor.forClass(String.class);

		final String callId = UUID.randomUUID().toString();
		sendStringMessageWithHeaders(qdist012, classpathToString("qdist012/qdist012-happyUtenVedlegg.xml"), callId);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist008);
			assertEquals(callId, responseTextMessage.getStringProperty(CALL_ID));
			String response = responseTextMessage.getText();
			assertNotNull(response);

			//Alle felter bortsett fra objektreferanse verifiseres her
			String cleanedResponse = replaceUuidBetween(response, "dokumentObjektReferanse", "<dokumentObjektReferanse>", "</dokumentObjektReferanse>");
			assertThat(cleanedResponse).isEqualToIgnoringWhitespace(classpathToString("qdist008/distribuerforsendelse_example_happypathMedVedlegg.xml"));

			//verifiser at riktige objekt lagres til bucket
			DistribuerForsendelse unmarshaledResponse = unmarshalDistribuerForsendelseFromXmlString(response);
			Mockito.verify(bucketStorage, times(3))
					.upload(argCaptorDokumentObjektReferanse.capture(), argCaptorDokdistDokument.capture(), eq(BESTILLINGS_ID));

			DokdistDokument dokdistDokument1 = JsonSerializer.deserialize(argCaptorDokdistDokument.getAllValues()
					.get(0), DokdistDokument.class);
			DokdistDokument dokdistDokument2 = JsonSerializer.deserialize(argCaptorDokdistDokument.getAllValues()
					.get(1), DokdistDokument.class);
			DokdistDokument dokdistDokument3 = JsonSerializer.deserialize(argCaptorDokdistDokument.getAllValues()
					.get(2), DokdistDokument.class);
			assertEquals(new String(TEST_FILE_BYTES1), new String(dokdistDokument1.getPdf()));
			assertEquals(new String(TEST_FILE_BYTES2), new String(dokdistDokument2.getPdf()));
			assertEquals(new String(TEST_FILE_BYTES3), new String(dokdistDokument3.getPdf()));

			//objektreferanse verifiseres her
			assertEquals(argCaptorDokumentObjektReferanse.getAllValues().get(0), unmarshaledResponse.getDistribusjonbestilling()
					.getDokumenter()
					.get(0)
					.getDokumentObjektReferanse());
			assertEquals(argCaptorDokumentObjektReferanse.getAllValues().get(1), unmarshaledResponse.getDistribusjonbestilling()
					.getDokumenter()
					.get(1)
					.getDokumentObjektReferanse());
			assertEquals(argCaptorDokumentObjektReferanse.getAllValues().get(2), unmarshaledResponse.getDistribusjonbestilling()
					.getDokumenter()
					.get(2)
					.getDokumentObjektReferanse());
		});
	}

	@Test
	public void shouldThrowFunctionalExceptionMissingBestillingsId() throws Exception {
		String message = classpathToString("qdist012/qdist012-happy.xml");
		jmsTemplate.send(qdist012, session -> {
			TextMessage msg = session.createTextMessage();
			msg.setText(message);
			msg.setStringProperty(JOURNALPOST_ID_ATTRIBUTE, JOURNALPOST_ID);
			return msg;
		});

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist012FunksjonellFeil);
			assertNotNull(responseTextMessage);
			assertEquals(message, responseTextMessage.getText());
			assertEquals(JOURNALPOST_ID, responseTextMessage.getStringProperty(JOURNALPOST_ID_ATTRIBUTE));
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), eq(BESTILLINGS_ID));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowFunctionalExceptionEmptyBestillingsId() throws Exception {
		String message = classpathToString("qdist012/qdist012-happy.xml");
		jmsTemplate.send(qdist012, session -> {
			TextMessage msg = session.createTextMessage();
			msg.setText(message);
			msg.setStringProperty(BESTILLINGS_ID_ATTRIBUTE, "");
			msg.setStringProperty(JOURNALPOST_ID_ATTRIBUTE, JOURNALPOST_ID);
			return msg;
		});

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist012FunksjonellFeil);
			assertNotNull(responseTextMessage);
			assertEquals(message, responseTextMessage.getText());
			assertEquals("", responseTextMessage.getStringProperty(BESTILLINGS_ID_ATTRIBUTE));
			assertEquals(JOURNALPOST_ID, responseTextMessage.getStringProperty(JOURNALPOST_ID_ATTRIBUTE));
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), eq(BESTILLINGS_ID));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowFunctionalExceptionMissingJournalpostIdHeader() throws Exception {
		String message = classpathToString("qdist012/qdist012-happy.xml");
		jmsTemplate.send(qdist012, session -> {
			TextMessage msg = session.createTextMessage();
			msg.setText(message);
			msg.setStringProperty(BESTILLINGS_ID_ATTRIBUTE, BESTILLINGS_ID);
			return msg;
		});
		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist012FunksjonellFeil);
			assertNotNull(responseTextMessage);
			assertEquals(message, responseTextMessage.getText());
			assertEquals(BESTILLINGS_ID, responseTextMessage.getStringProperty(BESTILLINGS_ID_ATTRIBUTE));
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), eq(BESTILLINGS_ID));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowFunctionalExceptionEmptyJournalpostIdheader() throws Exception {
		String message = classpathToString("qdist012/qdist012-happy.xml");
		jmsTemplate.send(qdist012, session -> {
			TextMessage msg = session.createTextMessage();
			msg.setText(message);
			msg.setStringProperty(BESTILLINGS_ID_ATTRIBUTE, BESTILLINGS_ID);
			msg.setStringProperty(JOURNALPOST_ID_ATTRIBUTE, "");
			return msg;
		});

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			TextMessage responseTextMessage = receiveTextMessage(qdist012FunksjonellFeil);
			assertNotNull(responseTextMessage);
			assertEquals(message, responseTextMessage.getText());
			assertEquals(BESTILLINGS_ID, responseTextMessage.getStringProperty(BESTILLINGS_ID_ATTRIBUTE));
			assertEquals("", responseTextMessage.getStringProperty(JOURNALPOST_ID_ATTRIBUTE));
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), eq(BESTILLINGS_ID));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowBucketTechnicalException() throws Exception {
		doThrow(new FailedBucketUploadTechnicalException("Feilet å laste opp dokument til Google Cloud Storage.")).when(bucketStorage)
				.upload(any(), any(), eq(BESTILLINGS_ID));
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.OK.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)
				.withBodyFile("saf/safGraphQlResponse-happy.json")));
		stubFor(get(SAF_HENT_DOKUMENT_ARKIV).willReturn(
				aResponse().withStatus(HttpStatus.OK.value())
						.withHeader(org.springframework.http.HttpHeaders.CONTENT_TYPE, APPLICATION_PDF_VALUE)
						.withBody(Base64.getEncoder().encode(TEST_FILE_BYTES1))));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			String response = receiveFromQueueAndAssertHeaders(qdist012Bq);
			assertNotNull(response);
			assertEquals(message, response);
		});
		Mockito.verify(bucketStorage, times(1)).upload(any(), any(), any());
		verify(exactly(1), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(1), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowSafTechnicalException() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.INTERNAL_SERVER_ERROR.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			String response = receiveFromQueueAndAssertHeaders(qdist012Bq);
			assertNotNull(response);
			assertEquals(message, response);
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), any());
		verify(exactly(4), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowSafFunctionalException() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.NOT_FOUND.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			String response = receiveFromQueueAndAssertHeaders(qdist012FunksjonellFeil);
			assertNotNull(response);
			assertEquals(message, response);
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), any());
		verify(exactly(1), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowHentDokumentTechnicalException() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.OK.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)
				.withBodyFile("saf/safGraphQlResponse-happy.json")));
		stubFor(get(SAF_HENT_DOKUMENT_ARKIV).willReturn(
				aResponse().withStatus(HttpStatus.INTERNAL_SERVER_ERROR.value())
						.withBody("""
								{"timestamp":"2025-07-21T07:45:37.626+00:00","status":500,"error":"Internal Server Error","message":"No message available","path":"/rest/hentdokument/arkivId/arkivDokumentInfoIdHoveddok/ARKIV"}
								""")));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> {
			String response = receiveFromQueueAndAssertHeaders(qdist012Bq);
			assertNotNull(response);
			assertEquals(message, response);
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), any());
		verify(exactly(1), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(4), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void shouldThrowHentDokumentFunctionalException() throws Exception {
		stubFor(post(SAF_GRAPHQL_URL).willReturn(aResponse().withStatus(HttpStatus.OK.value())
				.withHeader(HttpHeaders.CONTENT_TYPE, APPLICATION_JSON_VALUE)
				.withBodyFile("saf/safGraphQlResponse-happy.json")));
		stubFor(get(SAF_HENT_DOKUMENT_ARKIV).willReturn(
				aResponse().withStatus(HttpStatus.NOT_FOUND.value()).withBody("""
						{"timestamp":"2025-07-21T07:45:37.626+00:00","status":401,"error":"Unauthorized","message":"No message available","path":"/rest/hentdokument/arkivId/arkivDokumentInfoIdHoveddok/ARKIV"}
						""")));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
			String response = receiveFromQueueAndAssertHeaders(qdist012FunksjonellFeil);
			assertNotNull(response);
			assertEquals(message, response);
		});
		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), any());
		verify(exactly(1), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(1), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	@Test
	public void skalForkasteDuplikatForsendelse() throws Exception {
		// Forsendelse for gitt journalpostId eksisterer allerede, men med en annen bestillingsId.
		// Dette kan skje dersom en race condition oppstår i rdist002, hvor to forsendelser for samme
		// journalpostId opprettes samtidig, og begge havner på qdist012 med forskjellig bestillingsId.
		transactionTemplate.executeWithoutResult(_ ->
				distribuerJournalpostInfoRepository.persist(DistribuerJournalpostInfo.builder()
				.journalpostId(Long.parseLong(JOURNALPOST_ID))
				.bestillingsId("en-annen-bestillings-id")
				.opprettetAv("test")
				.opprettetDato(LocalDateTime.now())
				.build()));

		String message = classpathToString("qdist012/qdist012-happy.xml");
		sendStringMessageWithHeaders(qdist012, message);

		Mockito.verify(bucketStorage, times(0)).upload(any(), any(), any());
		verify(exactly(0), postRequestedFor(urlEqualTo(SAF_GRAPHQL_URL)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_ARKIV)));
		verify(exactly(0), getRequestedFor(urlEqualTo(SAF_HENT_DOKUMENT_SLADDET)));
	}

	private void sendStringMessageWithHeaders(Queue queue, final String message) {
		sendStringMessageWithHeaders(queue, message, null);
	}

	private void sendStringMessageWithHeaders(Queue queue, final String message, final String callId) {
		jmsTemplate.send(queue, session -> {
			TextMessage msg = session.createTextMessage();
			msg.setText(message);
			if (callId != null) {
				msg.setStringProperty(CALL_ID, callId);
			}
			msg.setStringProperty(BESTILLINGS_ID_ATTRIBUTE, BESTILLINGS_ID);
			msg.setStringProperty(JOURNALPOST_ID_ATTRIBUTE, JOURNALPOST_ID);
			return msg;
		});
	}

	private String classpathToString(String classpathResource) throws IOException {
		try (InputStream inputStream = new ClassPathResource(classpathResource).getInputStream()) {
			return IOUtils.toString(inputStream, UTF_8);
		}
	}

	protected TextMessage receiveTextMessage(final Queue queue) {
		return (TextMessage) jmsTemplate.receive(queue);
	}

	@SuppressWarnings("unchecked")
	private String receiveFromQueueAndAssertHeaders(Queue queue) throws JMSException {
		TextMessage textMessage = (TextMessage) jmsTemplate.receive(queue);
		assertEquals(BESTILLINGS_ID, textMessage.getStringProperty(BESTILLINGS_ID_ATTRIBUTE));
		assertEquals(JOURNALPOST_ID, textMessage.getStringProperty(JOURNALPOST_ID_ATTRIBUTE));
		return textMessage.getText();
	}

	private String replaceUuidBetween(String theString, String value, String open, String close) {
		return theString.replaceAll("(" + open + ")[0-9a-fA-F]{8}\\-[0-9a-fA-F]{4}\\-[0-9a-fA-F]{4}\\-[0-9a-fA-F]{4}\\-[0-9a-fA-F]{12}(" + close + ")", "$1" + value + "$2");
	}

	private DistribuerForsendelse unmarshalDistribuerForsendelseFromXmlString(String xmlString) {
		try {
			JAXBContext jaxbContext = JAXBContext.newInstance(DistribuerForsendelse.class);
			Unmarshaller unmarshaller = jaxbContext.createUnmarshaller();
			return (DistribuerForsendelse) unmarshaller.unmarshal(new StringReader(xmlString));
		} catch (JAXBException | IllegalArgumentException e) {
			throw new IllegalArgumentException("Kunne ikke marshalle bestilling til xmlString");
		}
	}

	void stubNaisTexasToken() {
		stubFor(post("/nais-texas")
				.willReturn(aResponse()
						.withStatus(OK.value())
						.withHeader(CONTENT_TYPE, APPLICATION_JSON_VALUE)
						.withBodyFile("nais-texas/token_response.json")));
	}
}


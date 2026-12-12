package com.teamplespace.identity.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.teamplespace.identity.service.AuthSecrets;
import com.teamplespace.identity.service.AuthService;
import com.teamplespace.identity.service.ChallengeMail;
import com.teamplespace.identity.service.OAuthGateway;
import com.teamplespace.platform.cleanup.ExpiredDataCleanup;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import jakarta.servlet.http.Cookie;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
	"teamplespace.auth.secret=integration-test-key-not-for-production-2026",
	"teamplespace.auth.frontend-origin=http://localhost:5174",
	"teamplespace.auth.backend-origin=http://localhost:8081",
	"teamplespace.auth.secure-cookie=false",
	"teamplespace.auth.mail-from=noreply@example.test",
	"spring.mail.host=127.0.0.1",
	"teamplespace.auth.terms-version=test-v1",
	"teamplespace.auth.terms-url=http://localhost:5174/legal/terms",
	"teamplespace.auth.privacy-version=test-v1",
	"teamplespace.auth.privacy-url=http://localhost:5174/legal/privacy",
	"teamplespace.auth.google.client-id=test-client",
	"teamplespace.auth.google.client-secret=test-secret",
	"teamplespace.auth.challenges-per-address=8",
	"teamplespace.auth.anonymous-sessions-per-address=12"
})
@AutoConfigureMockMvc
class AuthIntegrationTests {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired AuthService auth;
	@Autowired AuthSecrets secrets;
	@Autowired ExpiredDataCleanup cleanup;
	@LocalServerPort int port;
	@MockitoBean ChallengeMail mail;
	@MockitoBean OAuthGateway oauth;
	final ObjectMapper json=new ObjectMapper();
	final Map<String,String> codes=new ConcurrentHashMap<>();

	@BeforeEach void setupMail() {
		doAnswer(invocation->{codes.put(invocation.getArgument(0),invocation.getArgument(1));return null;}).when(mail).send(anyString(),anyString());
	}

	class Browser {
		Cookie cookie;
		String csrf;
		String email=UUID.randomUUID()+"@example.test";
		final String address;
		Browser() throws Exception { this(null); }
		Browser(String address) throws Exception { this.address=address;bootstrap(); }
		MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder request) {
			return address==null ? request : request.with(r->{r.setRemoteAddr(address);return r;});
		}
		void bootstrap() throws Exception {
			var req=from(get("/v1/auth/bootstrap"));if(cookie!=null)req.cookie(cookie);
			var response=mvc.perform(req).andReturn().getResponse();assertThat(response.getStatus()).isEqualTo(200);
			if(response.getCookie(AuthService.COOKIE)!=null)cookie=response.getCookie(AuthService.COOKIE);
			csrf=body(response).get("csrfToken").asString();
		}
		MockHttpServletResponse send(MockHttpServletRequestBuilder request,Object value) throws Exception {
			from(request).cookie(cookie).header("Origin","http://localhost:5174").header("X-CSRF-Token",csrf);
			if(value!=null)request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(value));
			return mvc.perform(request).andReturn().getResponse();
		}
		String challenge(String purpose) throws Exception {
			var response=send(post("/v1/auth/challenges"),Map.of("email",email,"purpose",purpose));
			assertThat(response.getStatus()).isEqualTo(202);return body(response).get("challengeId").asString();
		}
		JsonNode login() throws Exception {
			String challenge=challenge("login");
			var response=send(post("/v1/auth/sessions"),Map.of("challengeId",challenge,"code",codes.get(email)));
			assertThat(response.getStatus()).isEqualTo(201);cookie=response.getCookie(AuthService.COOKIE);bootstrap();return body(response).get("user");
		}
	}

	@Test void realHttpBootstrapUsesCookieAndNoStore() throws Exception {
		var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/v1/auth/bootstrap")).GET().build(),HttpResponse.BodyHandlers.ofString());
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Set-Cookie").orElseThrow()).contains("HttpOnly","SameSite=Lax");
		assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
		assertThat(json.readTree(response.body()).get("status").asString()).isEqualTo("anonymous");
	}

	@Test void loginRotatesSessionAndRequiresExplicitConsent() throws Exception {
		var browser=new Browser();Cookie old=browser.cookie;JsonNode user=browser.login();
		assertThat(browser.cookie.getValue()).isNotEqualTo(old.getValue());
		assertThat(mvc.perform(get("/v1/me").cookie(old)).andReturn().getResponse().getStatus()).isEqualTo(401);
		var missing=browser.send(patch("/v1/me"),Map.of("name","정혁","version",1));
		assertCode(missing,422,"REQUIRED_CONSENT");
		var accepted=browser.send(patch("/v1/me"),Map.of("name","정혁","version",1,"consentVersions",Map.of("terms","test-v1","privacy","test-v1")));
		assertThat(accepted.getStatus()).isEqualTo(200);assertThat(body(accepted).get("onboardingStatus").asString()).isEqualTo("completed");
		assertThat(body(accepted).get("id").asString()).isEqualTo(user.get("id").asString());
		var stale=browser.send(patch("/v1/me"),Map.of("name","다른 이름","version",1));
		assertCode(stale,409,"VERSION_CONFLICT");
		assertThat(body(stale).at("/error/currentVersions/userVersion").asLong()).isEqualTo(body(accepted).get("version").asLong());
	}

	@Test void csrfAndOriginAreCheckedBeforeSendingEmail() throws Exception {
		var browser=new Browser();
		var request=post("/v1/auth/challenges").cookie(browser.cookie).contentType(MediaType.APPLICATION_JSON)
			.content(json.writeValueAsString(Map.of("email",browser.email,"purpose","login")));
		assertCode(mvc.perform(request).andReturn().getResponse(),403,"CSRF_INVALID");
		request.header("X-CSRF-Token",browser.csrf).header("Origin","https://attacker.example");
		assertThat(mvc.perform(request).andReturn().getResponse().getStatus()).isEqualTo(403);
		assertThat(codes).doesNotContainKey(browser.email);
	}

	@Test void wrongAttemptsPersistAndBlockTheCorrectCode() throws Exception {
		var browser=new Browser();String id=browser.challenge("login");String correct=codes.get(browser.email);
		for(int i=0;i<5;i++)assertCode(browser.send(post("/v1/auth/sessions"),Map.of("challengeId",id,"code","wrong")),422,"INVALID_CODE");
		assertCode(browser.send(post("/v1/auth/sessions"),Map.of("challengeId",id,"code",correct)),422,"INVALID_CODE");
		assertThat(jdbc.sql("SELECT attempts FROM auth_challenges WHERE id=UUID_TO_BIN(?)").param(id).query(Integer.class).single()).isEqualTo(5);
	}

	@Test void expiredOrOtherBrowserChallengeCannotAuthenticate() throws Exception {
		var browser=new Browser();String id=browser.challenge("login");var other=new Browser();
		assertCode(other.send(post("/v1/auth/sessions"),Map.of("challengeId",id,"code",codes.get(browser.email))),422,"INVALID_CODE");
		jdbc.sql("UPDATE auth_challenges SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=UUID_TO_BIN(?)").param(id).update();
		assertCode(browser.send(post("/v1/auth/sessions"),Map.of("challengeId",id,"code",codes.get(browser.email))),410,"CHALLENGE_EXPIRED");
	}

	// 메일은 코드를 저장한 트랜잭션이 끝난 뒤에 보낸다
	@Test void mailIsSentAfterTheChallengeIsCommitted() throws Exception {
		var browser=new Browser();AtomicBoolean inTransaction=new AtomicBoolean(true);
		doAnswer(invocation->{inTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());codes.put(invocation.getArgument(0),invocation.getArgument(1));return null;})
			.when(mail).send(eq(browser.email),anyString());
		String id=browser.challenge("login");
		assertThat(inTransaction.get()).isFalse();
		assertThat(jdbc.sql("SELECT state FROM auth_challenges WHERE id=UUID_TO_BIN(?)").param(id).query(String.class).single()).isEqualTo("pending");
	}

	// 보내지 못한 코드는 지워 쓸 수 없게 하고 요청 제한에도 세지 않아 바로 다시 요청할 수 있다
	@Test void failedMailRemovesTheCodeAndAllowsRetry() throws Exception {
		var browser=new Browser();
		doAnswer(invocation->{throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE,60);}).when(mail).send(eq(browser.email),anyString());
		for(int i=0;i<6;i++)assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","login")),503,"PROVIDER_UNAVAILABLE");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM auth_challenges WHERE email_normalized=?").param(browser.email).query(Integer.class).single()).isZero();
		setupMail();
		browser.login();
	}

	// 메일을 보내지 못하면 이메일 기준 횟수만 돌려주고 접속 주소와 브라우저 기준 횟수는 남긴다
	@Test void failedMailRestoresOnlyEmailCounts() throws Exception {
		String address=publicAddress();
		var browser=new Browser(address);
		String session=jdbc.sql("SELECT BIN_TO_UUID(id) FROM auth_sessions WHERE token_hash=?").param(secrets.hash(browser.cookie.getValue())).query(String.class).single();
		doAnswer(invocation->{throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE,60);}).when(mail).send(eq(browser.email),anyString());
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","login")),503,"PROVIDER_UNAVAILABLE");
		assertThat(requests("email:"+browser.email)).isZero();
		assertThat(requests("email-ip:"+browser.email+":"+address)).isZero();
		assertThat(requests("ip:"+address)).isEqualTo(1);
		assertThat(requests("browser:"+session)).isEqualTo(1);
	}

	int requests(String bucket) {
		return jdbc.sql("SELECT requests FROM auth_rate_limits WHERE bucket_hash=?").param(secrets.hash(bucket)).query(Integer.class).single();
	}

	// 메일을 보내는 사이 제한 구간이 새로 시작됐으면 새 구간의 횟수는 건드리지 않는다
	@Test void failedMailKeepsCountsOfANewWindow() throws Exception {
		var browser=new Browser();
		byte[] bucket=secrets.hash("email:"+browser.email);
		doAnswer(invocation->{
			jdbc.sql("UPDATE auth_rate_limits SET window_started_at=UTC_TIMESTAMP(6)+INTERVAL 1 SECOND,requests=3 WHERE bucket_hash=?").param(bucket).update();
			throw new ApiException(ErrorCode.PROVIDER_UNAVAILABLE,60);
		}).when(mail).send(eq(browser.email),anyString());
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","login")),503,"PROVIDER_UNAVAILABLE");
		assertThat(jdbc.sql("SELECT requests FROM auth_rate_limits WHERE bucket_hash=?").param(bucket).query(Integer.class).single()).isEqualTo(3);
	}

	// 용도를 빼면 입력 오류다
	// 정리가 돌아도 만료된 지 하루가 안 된 코드는 남아 만료로 알린다
	@Test void recentlyExpiredChallengeSurvivesCleanup() throws Exception {
		var browser=new Browser();String id=browser.challenge("login");
		jdbc.sql("UPDATE auth_challenges SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE id=UUID_TO_BIN(?)").param(id).update();
		cleanup.run();
		assertCode(browser.send(post("/v1/auth/sessions"),Map.of("challengeId",id,"code",codes.get(browser.email))),410,"CHALLENGE_EXPIRED");
	}

	@Test void challengeWithoutPurposeIsAValidationError() throws Exception {
		var browser=new Browser();
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email)),422,"VALIDATION_FAILED");
		assertThat(codes).doesNotContainKey(browser.email);
	}

	@Test void challengeCooldownIsEnforced() throws Exception {
		var browser=new Browser();browser.challenge("login");
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","login")),429,"RATE_LIMITED");
	}

	// 주소별 한도는 설정 값을 따른다. 이 시험은 8로 둔다
	@Test void challengeLimitSurvivesNewSessions() throws Exception {
		String address=publicAddress();
		for(int i=0;i<8;i++)new Browser(address).challenge("login");
		var browser=new Browser(address);
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","login")),429,"RATE_LIMITED");
		assertThat(codes).doesNotContainKey(browser.email);
	}

	@Test void anonymousSessionIssuanceIsLimitedPerAddress() throws Exception {
		String address=publicAddress();
		var kept=new Browser(address);
		for(int i=1;i<12;i++)assertThat(mvc.perform(get("/v1/auth/bootstrap").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse().getStatus()).isEqualTo(200);
		assertCode(mvc.perform(get("/v1/auth/bootstrap").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse(),429,"RATE_LIMITED");
		kept.bootstrap();
		new Browser(publicAddress());
	}

	// 구간 중간에 한도를 넘기면 구간이 끝날 때까지 남은 시간을 알려 준다
	@Test void rateLimitRetryAfterIsTheRemainingWindow() throws Exception {
		String address=publicAddress();
		for(int i=0;i<12;i++)assertThat(mvc.perform(get("/v1/auth/bootstrap").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse().getStatus()).isEqualTo(200);
		jdbc.sql("UPDATE auth_rate_limits SET window_started_at=window_started_at-INTERVAL 1800 SECOND WHERE bucket_hash=?").param(secrets.hash("anon-ip:"+address)).update();
		var refused=mvc.perform(get("/v1/auth/bootstrap").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse();
		assertCode(refused,429,"RATE_LIMITED");
		assertThat(Integer.parseInt(refused.getHeader("Retry-After"))).isBetween(1790,1800);
	}

	@Test void socialLoginStartSharesTheAnonymousSessionLimit() throws Exception {
		String address=publicAddress();
		for(int i=0;i<12;i++)assertThat(mvc.perform(get("/v1/auth/bootstrap").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse().getStatus()).isEqualTo(200);
		// 쿠키 없이 소셜 로그인을 시작해도 같은 주소의 익명 세션 한도에 걸린다
		var refused=mvc.perform(get("/v1/auth/oauth/google/authorize").with(r->{r.setRemoteAddr(address);return r;})).andReturn().getResponse();
		assertCode(refused,429,"RATE_LIMITED");
		assertThat(refused.getHeaders("Set-Cookie")).isEmpty();
		String other=publicAddress();
		assertThat(mvc.perform(get("/v1/auth/oauth/google/authorize").with(r->{r.setRemoteAddr(other);return r;})).andReturn().getResponse().getStatus()).isEqualTo(302);
	}

	@Test void oneAddressCannotUseUpTheEmailOwnersQuota() throws Exception {
		String email=UUID.randomUUID()+"@example.test";
		var attacker=new Browser(publicAddress());attacker.email=email;
		for(int i=0;i<5;i++){attacker.challenge("login");allowNextChallenge(email);}
		assertCode(attacker.send(post("/v1/auth/challenges"),Map.of("email",email,"purpose","login")),429,"RATE_LIMITED");
		var owner=new Browser(publicAddress());owner.email=email;
		owner.challenge("login");
	}

	// 같은 주소의 60초 재요청 간격만 건너뛴다
	void allowNextChallenge(String email) {
		jdbc.sql("UPDATE auth_challenges SET created_at=created_at-INTERVAL 2 MINUTE WHERE email_normalized=?").param(email).update();
	}

	// 실행마다 다른 공인 주소를 써서 요청 제한 기록이 섞이지 않게 한다
	static String publicAddress() {
		var random=java.util.concurrent.ThreadLocalRandom.current();
		return "198.18."+random.nextInt(256)+"."+random.nextInt(1,255);
	}

	@Test void corsOnlyAcceptsConfiguredCredentialOrigin() throws Exception {
		var allowed=mvc.perform(options("/v1/auth/challenges").header("Origin","http://localhost:5174")
			.header("Access-Control-Request-Method","POST").header("Access-Control-Request-Headers","X-CSRF-Token,Content-Type")).andReturn().getResponse();
		assertThat(allowed.getStatus()).isEqualTo(200);
		assertThat(allowed.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5174");
		assertThat(allowed.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
		var denied=mvc.perform(options("/v1/auth/challenges").header("Origin","https://attacker.example")
			.header("Access-Control-Request-Method","POST")).andReturn().getResponse();
		assertThat(denied.getStatus()).isEqualTo(403);assertThat(denied.getHeader("Access-Control-Allow-Origin")).isNull();
	}

	@Test void logoutRevokesAuthentication() throws Exception {
		var browser=new Browser();browser.login();Cookie active=browser.cookie;
		assertThat(browser.send(delete("/v1/auth/session"),null).getStatus()).isEqualTo(204);
		assertThat(mvc.perform(get("/v1/me").cookie(active)).andReturn().getResponse().getStatus()).isEqualTo(401);
	}

	@Test void reauthenticationIsBoundToUserSessionAndDeletionRevokesAccess() throws Exception {
		var browser=new Browser();JsonNode user=browser.login();
		jdbc.sql("UPDATE auth_challenges SET created_at=UTC_TIMESTAMP(6)-INTERVAL 61 SECOND WHERE email_normalized=?").param(browser.email).update();
		String challenge=browser.challenge("reauth");
		var verified=browser.send(post("/v1/auth/reauthentications"),Map.of("challengeId",challenge,"code",codes.get(browser.email)));
		assertThat(verified.getStatus()).isEqualTo(201);String proof=body(verified).get("reauthProof").asString();
		var other=new Browser();other.login();
		assertCode(other.send(delete("/v1/me"),Map.of("reauthProof",proof,"confirmationText","탈퇴")),401,"REAUTH_REQUIRED");
		assertThat(browser.send(delete("/v1/me"),Map.of("reauthProof",proof,"confirmationText","탈퇴")).getStatus()).isEqualTo(202);
		assertThat(browser.send(get("/v1/me"),null).getStatus()).isEqualTo(401);
		assertThat(jdbc.sql("SELECT status FROM users WHERE id=UUID_TO_BIN(?)").param(user.get("id").asString()).query(String.class).single()).isEqualTo("deleted");
	}

	@Test void revokedSessionCannotIssueAnotherSession() throws Exception {
		var browser=new Browser();
		var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(browser.cookie);
		var snapshot=auth.session(request);auth.revoke(snapshot.id());
		org.assertj.core.api.Assertions.assertThatThrownBy(()->auth.login(snapshot,"email",browser.email,browser.email,new MockHttpServletResponse()))
			.isInstanceOf(com.teamplespace.platform.error.ApiException.class).hasMessage("UNAUTHENTICATED");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM users WHERE primary_email=?").param(browser.email).query(Integer.class).single()).isZero();
	}

	@Test void sessionCanOnlyBeRotatedOnce() throws Exception {
		var browser=new Browser();var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(browser.cookie);
		var snapshot=auth.session(request);
		auth.login(snapshot,"email",browser.email,browser.email,new MockHttpServletResponse());
		org.assertj.core.api.Assertions.assertThatThrownBy(()->auth.login(snapshot,"email",browser.email,browser.email,new MockHttpServletResponse()))
			.isInstanceOf(com.teamplespace.platform.error.ApiException.class).hasMessage("UNAUTHENTICATED");
	}

	@Test void googleCannotUseExistingSsoSessionAsReauthentication() throws Exception {
		var browser=new Browser();browser.login();
		assertCode(browser.send(get("/v1/auth/oauth/google/authorize").param("purpose","reauth"),null),401,"REAUTH_REQUIRED");
	}

	@Test void verifiedGoogleEmailCanReauthenticateWithoutAddingEmailLogin() throws Exception {
		var browser=new Browser();
		var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(browser.cookie);
		var response=new MockHttpServletResponse();
		auth.login(auth.session(request),"google",UUID.randomUUID().toString(),browser.email,response);
		browser.cookie=response.getCookie(AuthService.COOKIE);browser.bootstrap();
		var user=body(browser.send(get("/v1/me"),null));
		assertThat(user.get("canEmailReauth").asBoolean()).isTrue();
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",UUID.randomUUID()+"@example.test","purpose","reauth")),401,"REAUTH_REQUIRED");
		String challenge=browser.challenge("reauth");
		var proof=browser.send(post("/v1/auth/reauthentications"),Map.of("challengeId",challenge,"code",codes.get(browser.email)));
		assertThat(proof.getStatus()).isEqualTo(201);
		assertThat(body(proof).get("reauthProof").asString()).isNotBlank();
		assertThat(jdbc.sql("SELECT provider FROM auth_identities WHERE user_id=UUID_TO_BIN(?)")
			.param(user.get("id").asString()).query(String.class).list()).containsExactly("google");
	}

	@Test void unverifiedNaverEmailCannotBeUsedForEmailReauthentication() throws Exception {
		var browser=new Browser();
		var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(browser.cookie);
		var response=new MockHttpServletResponse();
		auth.login(auth.session(request),"naver",UUID.randomUUID().toString(),browser.email,response);
		browser.cookie=response.getCookie(AuthService.COOKIE);browser.bootstrap();
		assertThat(body(browser.send(get("/v1/me"),null)).get("canEmailReauth").asBoolean()).isFalse();
		assertCode(browser.send(post("/v1/auth/challenges"),Map.of("email",browser.email,"purpose","reauth")),401,"REAUTH_REQUIRED");
		assertThat(codes).doesNotContainKey(browser.email);
	}

	@Test void unverifiedNaverEmailDoesNotBlockEmailSignup() throws Exception {
		var naver=new Browser();
		String naverUser=naverLogin(naver);
		var owner=new Browser();owner.email=naver.email;
		JsonNode user=owner.login();
		assertThat(user.get("id").asString()).isNotEqualTo(naverUser);
		assertThat(jdbc.sql("SELECT BIN_TO_UUID(id) FROM users WHERE primary_email=?").param(naver.email).query(String.class).list()).containsExactly(user.get("id").asString());
	}

	@Test void naverSignupWithExistingEmailCreatesSeparateAccount() throws Exception {
		var owner=new Browser();JsonNode user=owner.login();
		var naver=new Browser();naver.email=owner.email;
		String naverUser=naverLogin(naver);
		assertThat(naverUser).isNotEqualTo(user.get("id").asString());
		assertThat(body(naver.send(get("/v1/me"),null)).get("email").isNull()).isTrue();
	}

	String naverLogin(Browser browser) throws Exception {
		var request=new org.springframework.mock.web.MockHttpServletRequest();request.setCookies(browser.cookie);
		var response=new MockHttpServletResponse();
		auth.login(auth.session(request),"naver",UUID.randomUUID().toString(),browser.email,response);
		browser.cookie=response.getCookie(AuthService.COOKIE);browser.bootstrap();
		return body(browser.send(get("/v1/me"),null)).get("id").asString();
	}

	@Test void unsafeOAuthReturnToIsRejected() throws Exception {
		var browser=new Browser();
		for(String target:new String[]{"https://evil.example","//evil.example","/\\evil","/%2f%2fevil","/settings?x=1","/projects/a/b"}) {
			assertCode(browser.send(get("/v1/auth/oauth/google/authorize").param("returnTo",target),null),422,"INVALID_RETURN_TO");
		}
	}

	@Test void errorResponseDeclaresUtf8() throws Exception {
		var response=new Browser().send(get("/v1/auth/oauth/google/authorize").param("returnTo","https://evil.example"),null);
		assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
	}

	@Test void oauthReturnToDropsQueryAndKeepsPath() throws Exception {
		var browser=new Browser();String[] state={null};
		when(oauth.authorizationUrl(anyString(),anyString(),anyString(),anyString(),anyString())).thenAnswer(invocation->{state[0]=invocation.getArgument(1);return "https://accounts.google.com/test";});
		when(oauth.exchange(anyString(),anyString(),anyString(),anyString(),anyString())).thenReturn(new OAuthGateway.Identity(UUID.randomUUID().toString(),browser.email));
		assertThat(browser.send(get("/v1/auth/oauth/google/authorize").param("returnTo","/projects/p-1/slides/s-1?fbclid=x#top"),null).getStatus()).isEqualTo(302);
		var success=browser.send(get("/v1/auth/oauth/google/callback").param("state",state[0]).param("code","test"),null);
		assertThat(success.getHeader("Location")).endsWith("/onboarding?returnTo=/projects/p-1/slides/s-1");
	}

	@Test void oauthStateIsBoundToBrowserAndCannotBeReused() throws Exception {
		var browser=new Browser();var other=new Browser();String[] state={null};
		when(oauth.authorizationUrl(anyString(),anyString(),anyString(),anyString(),anyString())).thenAnswer(invocation->{state[0]=invocation.getArgument(1);return "https://accounts.google.com/test";});
		when(oauth.exchange(anyString(),anyString(),anyString(),anyString(),anyString())).thenReturn(new OAuthGateway.Identity(UUID.randomUUID().toString(),browser.email));
		assertThat(browser.send(get("/v1/auth/oauth/google/authorize"),null).getStatus()).isEqualTo(302);
		var mismatch=other.send(get("/v1/auth/oauth/google/callback").param("state",state[0]).param("code","test"),null);
		assertThat(mismatch.getHeader("Location")).contains("OAUTH_STATE_MISMATCH");
		var success=browser.send(get("/v1/auth/oauth/google/callback").param("state",state[0]).param("code","test"),null);
		assertThat(success.getHeader("Location")).contains("/onboarding");
		var repeated=browser.send(get("/v1/auth/oauth/google/callback").param("state",state[0]).param("code","test"),null);
		assertThat(repeated.getHeader("Location")).contains("OAUTH_STATE_MISMATCH");
	}

	@Test void differentProviderWithSameEmailDoesNotMergeAccounts() throws Exception {
		var browser=new Browser();JsonNode user=browser.login();String[] state={null};
		when(oauth.authorizationUrl(anyString(),anyString(),anyString(),anyString(),anyString())).thenAnswer(invocation->{state[0]=invocation.getArgument(1);return "https://accounts.google.com/test";});
		when(oauth.exchange(anyString(),anyString(),anyString(),anyString(),anyString())).thenReturn(new OAuthGateway.Identity(UUID.randomUUID().toString(),browser.email));
		browser.send(get("/v1/auth/oauth/google/authorize"),null);
		var response=browser.send(get("/v1/auth/oauth/google/callback").param("state",state[0]).param("code","test"),null);
		assertThat(response.getHeader("Location")).contains("IDENTITY_CONFLICT");
		assertThat(body(browser.send(get("/v1/me"),null)).get("id").asString()).isEqualTo(user.get("id").asString());
		assertThat(jdbc.sql("SELECT COUNT(*) FROM users WHERE primary_email=?").param(browser.email).query(Integer.class).single()).isEqualTo(1);
	}

	JsonNode body(MockHttpServletResponse response) throws Exception { return json.readTree(response.getContentAsString()); }
	void assertCode(MockHttpServletResponse response,int status,String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(body(response).get("error").get("code").asString()).isEqualTo(code);
	}
}

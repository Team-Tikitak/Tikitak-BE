// access token 서명과 VU별 캐시 (#250에서 read-api-baseline.js에서 옮김)
//
// TokenService.createToken과 같은 형식
//   header  {"alg":"HS256","typ":"JWT"}
//   payload {"sub":"<memberId>","type":"access","iat":<sec>,"exp":<sec>,"jti":"<uuid>"} (키 순서도 같게)
//   base64url 패딩 없음(Base64.getUrlEncoder().withoutPadding()), 서명은 HMAC-SHA256(secret UTF-8)
//   앱은 서명을 문자열로 비교하므로 인코딩이 한 글자라도 다르면 AUTH009가 난다.
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import { Counter } from 'k6/metrics';

export const JWT_TTL_SECONDS = 24 * 60 * 60;

// VU가 서명한 토큰 수(VU마다 따로 캐시하므로 같은 회원이 여러 VU에서 서명될 수 있다)
const tokensSigned = new Counter('tokens_signed');

function uuidV4() {
	const b = new Uint8Array(crypto.randomBytes(16));
	b[6] = (b[6] & 0x0f) | 0x40;
	b[8] = (b[8] & 0x3f) | 0x80;
	const h = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
	return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export function signAccessToken(memberId, secret, nowSeconds) {
	const header = encoding.b64encode(JSON.stringify({ alg: 'HS256', typ: 'JWT' }), 'rawurl');
	const payload = encoding.b64encode(JSON.stringify({
		sub: String(memberId),
		type: 'access',
		iat: nowSeconds,
		exp: nowSeconds + JWT_TTL_SECONDS,
		jti: uuidV4(),
	}), 'rawurl');
	const unsigned = `${header}.${payload}`;
	return `${unsigned}.${crypto.hmac('sha256', secret, unsigned, 'base64rawurl')}`;
}

// VU마다 회원 ID → 토큰. 회원의 첫 요청 때 JWT_SECRET env로 서명한다(setup()에서 전원을 서명하지 않는다).
const tokenCache = {};

export function tokenFor(memberId) {
	let token = tokenCache[memberId];
	if (token === undefined) {
		token = signAccessToken(memberId, __ENV.JWT_SECRET, Math.floor(Date.now() / 1000));
		tokenCache[memberId] = token;
		tokensSigned.add(1);
	}
	return token;
}

// setup()에서 부른다. 없으면 실행을 멈춘다.
export function requireJwtSecret() {
	if (!__ENV.JWT_SECRET) {
		throw new Error('JWT_SECRET env가 필요하다(loadtest/.env 값). scripts/run-measure.sh는 자동으로 넘긴다.');
	}
}

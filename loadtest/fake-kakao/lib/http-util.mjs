// API·제어 서버가 함께 쓰는 HTTP 도우미(경로 추출, JSON 응답, 요청 본문 읽기).

const MAX_BODY_BYTES = 10240;

export function pathnameOf(req) {
	return (req.url || '').split('?')[0];
}

// 이미 만든 JSON 본문(Buffer)을 보낸다. 연결이 끊겼으면 아무것도 하지 않는다
export function sendJson(res, status, body) {
	if (res.destroyed) return;
	res.writeHead(status, {
		'Content-Type': 'application/json;charset=UTF-8',
		'Content-Length': body.length,
	});
	res.end(body);
}

// 객체를 JSON + 줄바꿈으로 보낸다(제어 포트 응답)
export function reply(res, status, obj) {
	const body = Buffer.from(JSON.stringify(obj) + '\n');
	res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': body.length });
	res.end(body);
}

export function readBody(req, cb) {
	let size = 0;
	const chunks = [];
	let done = false;
	req.on('data', (c) => {
		size += c.length;
		if (size > MAX_BODY_BYTES && !done) {
			done = true;
			cb(new Error('body too large'));
			req.destroy();
			return;
		}
		chunks.push(c);
	});
	req.on('end', () => {
		if (!done) {
			done = true;
			cb(null, Buffer.concat(chunks).toString('utf8'));
		}
	});
}

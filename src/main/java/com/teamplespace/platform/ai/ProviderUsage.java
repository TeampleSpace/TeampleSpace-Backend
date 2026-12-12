package com.teamplespace.platform.ai;

// 작업 하나를 실행하는 스레드에서 부른 AI 제공자 사용량을 모은다. 모으는 중이 아니면 버린다
public final class ProviderUsage {

	public record Totals(long calls, long inputTokens, long outputTokens, long webSearches) {
	}

	private static final ThreadLocal<long[]> CURRENT = new ThreadLocal<>();

	private ProviderUsage() {
	}

	public static void start() {
		CURRENT.set(new long[4]);
	}

	public static Totals finish() {
		long[] values = CURRENT.get();
		CURRENT.remove();
		return values == null ? new Totals(0, 0, 0, 0) : new Totals(values[0], values[1], values[2], values[3]);
	}

	public static void record(long calls, long inputTokens, long outputTokens, long webSearches) {
		long[] values = CURRENT.get();
		if (values != null) {
			values[0] += calls;
			values[1] += Math.max(0, inputTokens);
			values[2] += Math.max(0, outputTokens);
			values[3] += webSearches;
		}
	}

}

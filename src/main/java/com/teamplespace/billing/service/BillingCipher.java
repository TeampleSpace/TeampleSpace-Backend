package com.teamplespace.billing.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// 빌링키와 인증 키를 AES GCM으로 감싼다. 행 id를 함께 묶어 다른 행으로 옮긴 암호문은 풀리지 않는다
final class BillingCipher {

	record Sealed(byte[] ciphertext, byte[] iv) {
	}

	private static final SecureRandom RANDOM = new SecureRandom();

	private final SecretKeySpec key;

	BillingCipher(byte[] key) {
		this.key = new SecretKeySpec(key, "AES");
	}

	Sealed seal(String value, byte[] rowId) {
		byte[] iv = new byte[12];
		RANDOM.nextBytes(iv);
		try {
			Cipher cipher = cipher(Cipher.ENCRYPT_MODE, iv, rowId);
			return new Sealed(cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)), iv);
		}
		catch (GeneralSecurityException ex) {
			// 원인 메시지에 값이 섞이지 않게 새로 만든다
			throw new IllegalStateException("암호화하지 못했습니다");
		}
	}

	String open(byte[] ciphertext, byte[] iv, byte[] rowId) {
		try {
			return new String(cipher(Cipher.DECRYPT_MODE, iv, rowId).doFinal(ciphertext), StandardCharsets.UTF_8);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("복호화하지 못했습니다");
		}
	}

	private Cipher cipher(int mode, byte[] iv, byte[] rowId) throws GeneralSecurityException {
		Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(mode, key, new GCMParameterSpec(128, iv));
		cipher.updateAAD(rowId);
		return cipher;
	}
}

XEXKIT     := ../cidade-livre-xbox360/xexkit
TITLE      := cast360
# v1.1.0: BearSSL 0.6 vendorizado (subconjunto cliente TLS 1.2 do
# atualizador, reaproveitado do Free City). --gc-sections descarta o
# que o perfil escolhido nao referencia. A checagem so roda quando o
# Arthur escolhe PROCURAR ATUALIZACAO no menu (nada automatico ao
# abrir: abertura igual a v1.0).
BEARSSL_SRC := \
    src/bearssl/src/codec/ccopy.c src/bearssl/src/codec/dec16be.c src/bearssl/src/codec/dec32be.c src/bearssl/src/codec/dec64be.c \
    src/bearssl/src/codec/enc16be.c src/bearssl/src/codec/enc32be.c src/bearssl/src/codec/enc64be.c src/bearssl/src/ec/ec_all_m15.c src/bearssl/src/ec/ec_all_m31.c \
    src/bearssl/src/ec/ec_c25519_m15.c src/bearssl/src/ec/ec_c25519_m31.c src/bearssl/src/ec/ec_curve25519.c src/bearssl/src/ec/ec_p256_m15.c src/bearssl/src/ec/ec_p256_m31.c src/bearssl/src/ec/ec_prime_i15.c src/bearssl/src/ec/ec_prime_i31.c \
    src/bearssl/src/ec/ec_secp256r1.c src/bearssl/src/ec/ec_secp384r1.c src/bearssl/src/ec/ec_secp521r1.c src/bearssl/src/ec/ecdsa_atr.c \
    src/bearssl/src/ec/ecdsa_i15_bits.c src/bearssl/src/ec/ecdsa_i15_vrfy_asn1.c src/bearssl/src/ec/ecdsa_i15_vrfy_raw.c src/bearssl/src/ec/ecdsa_i31_bits.c src/bearssl/src/ec/ecdsa_i31_vrfy_asn1.c src/bearssl/src/ec/ecdsa_i31_vrfy_raw.c src/bearssl/src/ec/ecdsa_rta.c \
    src/bearssl/src/hash/dig_oid.c src/bearssl/src/hash/dig_size.c src/bearssl/src/hash/ghash_ctmul.c src/bearssl/src/hash/multihash.c \
    src/bearssl/src/hash/sha1.c src/bearssl/src/hash/sha2big.c src/bearssl/src/hash/sha2small.c \
    src/bearssl/src/int/i15_add.c src/bearssl/src/int/i15_bitlen.c src/bearssl/src/int/i15_decmod.c src/bearssl/src/int/i15_decode.c \
    src/bearssl/src/int/i15_decred.c src/bearssl/src/int/i15_encode.c src/bearssl/src/int/i15_fmont.c src/bearssl/src/int/i15_iszero.c \
    src/bearssl/src/int/i15_moddiv.c src/bearssl/src/int/i15_modpow.c src/bearssl/src/int/i15_modpow2.c src/bearssl/src/int/i15_montmul.c \
    src/bearssl/src/int/i15_mulacc.c src/bearssl/src/int/i15_muladd.c src/bearssl/src/int/i15_ninv15.c src/bearssl/src/int/i15_reduce.c \
    src/bearssl/src/int/i15_rshift.c src/bearssl/src/int/i15_sub.c src/bearssl/src/int/i15_tmont.c src/bearssl/src/int/i31_add.c \
    src/bearssl/src/int/i31_bitlen.c src/bearssl/src/int/i31_decmod.c src/bearssl/src/int/i31_decode.c src/bearssl/src/int/i31_decred.c \
    src/bearssl/src/int/i31_encode.c src/bearssl/src/int/i31_fmont.c src/bearssl/src/int/i31_iszero.c src/bearssl/src/int/i31_moddiv.c \
    src/bearssl/src/int/i31_modpow.c src/bearssl/src/int/i31_modpow2.c src/bearssl/src/int/i31_montmul.c src/bearssl/src/int/i31_mulacc.c \
    src/bearssl/src/int/i31_muladd.c src/bearssl/src/int/i31_ninv31.c src/bearssl/src/int/i31_reduce.c src/bearssl/src/int/i31_rshift.c \
    src/bearssl/src/int/i31_sub.c src/bearssl/src/int/i31_tmont.c src/bearssl/src/int/i32_div32.c src/bearssl/src/mac/hmac.c \
    src/bearssl/src/mac/hmac_ct.c src/bearssl/src/rand/hmac_drbg.c src/bearssl/src/rsa/rsa_i31_pkcs1_vrfy.c src/bearssl/src/rsa/rsa_i31_pub.c \
    src/bearssl/src/rsa/rsa_pkcs1_sig_unpad.c src/bearssl/src/ssl/prf.c src/bearssl/src/ssl/prf_sha256.c src/bearssl/src/ssl/prf_sha384.c \
    src/bearssl/src/ssl/ssl_client.c src/bearssl/src/ssl/ssl_engine.c src/bearssl/src/ssl/ssl_hashes.c src/bearssl/src/ssl/ssl_hs_client.c \
    src/bearssl/src/ssl/ssl_rec_chapol.c src/bearssl/src/ssl/ssl_rec_gcm.c src/bearssl/src/symcipher/aes_common.c src/bearssl/src/symcipher/aes_ct.c \
    src/bearssl/src/symcipher/aes_ct_ctr.c src/bearssl/src/symcipher/aes_ct_enc.c src/bearssl/src/symcipher/chacha20_ct.c src/bearssl/src/symcipher/poly1305_ctmul.c \
    src/bearssl/src/x509/x509_minimal.c
TITLE_SRC  := src/main.cpp src/cast_upd_install.cpp src/miniz/miniz_tinfl.c \
              src/upd_xbox.cpp $(BEARSSL_SRC)
TITLE_TOML := xex.toml
TITLE_FLAGS := -O2 -fno-math-errno -Isrc/bearssl/inc -Isrc/bearssl/src
# Atualizador/BearSSL ESCALAR (licao do Free City: -O3/-maltivec
# auto-vetorizava o EC e a verificacao do certificado falhava no
# VMX128 do console; sem -mcpu=cell/-funroll-loops no crypto).
.DEFAULT_GOAL := all
UPD_SCALAR_FLAGS := -O1 -mcpu=powerpc64 -mtune=powerpc64 -fno-unroll-loops -mno-altivec -fno-tree-vectorize -fno-strict-aliasing -fwrapv
build/cast360/obj/src/bearssl/%.c.o: src/bearssl/%.c
	@mkdir -p $(dir $@)
	@echo [$(notdir $<) escalar]
	@$(CC) $(XEXKIT_CFLAGS) $(TITLE_FLAGS) $(UPD_SCALAR_FLAGS) -MMD -MP -c $< -o $@
build/cast360/obj/src/miniz/miniz_tinfl.c.o: src/miniz/miniz_tinfl.c
	@mkdir -p $(dir $@)
	@echo [miniz_tinfl.c escalar]
	@$(CC) $(XEXKIT_CFLAGS) $(TITLE_FLAGS) $(UPD_SCALAR_FLAGS) -MMD -MP -c $< -o $@
build/cast360/obj/src/cast_upd_install.cpp.o: src/cast_upd_install.cpp
	@mkdir -p $(dir $@)
	@echo [cast_upd_install.cpp escalar]
	@$(CXX) $(XEXKIT_CXXFLAGS) $(TITLE_FLAGS) $(UPD_SCALAR_FLAGS) -MMD -MP -c $< -o $@
build/cast360/obj/src/upd_xbox.cpp.o: src/upd_xbox.cpp
	@mkdir -p $(dir $@)
	@echo [upd_xbox.cpp escalar]
	@$(CXX) $(XEXKIT_CXXFLAGS) $(TITLE_FLAGS) $(UPD_SCALAR_FLAGS) -MMD -MP -c $< -o $@

all: title
include $(XEXKIT)/mk/xexkit.mk

#include <openssl/rand.h>
#include <openssl/sha.h>
#include <rsec/rsec.h>

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <string>

static_assert(sizeof(void*) == 4 && sizeof(size_t) == 4, "wasm32 pointer/size_t assumptions");
static_assert(sizeof(rsec_buffer_t) == 8 && offsetof(rsec_buffer_t, len) == 4);
static_assert(sizeof(rsec_auth_key_t) == 16 && offsetof(rsec_auth_key_t, public_key) == 8);
static_assert(sizeof(rsec_credential_policy_t) == 24 && offsetof(rsec_credential_policy_t, auth_keys) == 16 && offsetof(rsec_credential_policy_t, auth_key_count) == 20);
static_assert(sizeof(rsec_commit_t) == 32 && offsetof(rsec_commit_t, commit) == 8 && offsetof(rsec_commit_t, group_info) == 16 && offsetof(rsec_commit_t, epoch) == 24);
static_assert(sizeof(rsec_sealed_content_t) == 24 && offsetof(rsec_sealed_content_t, commitment) == 8 && offsetof(rsec_sealed_content_t, ciphertext) == 16);
static_assert(sizeof(rsec_attachment_t) == 24 && offsetof(rsec_attachment_t, digest) == 8 && offsetof(rsec_attachment_t, ciphertext) == 16);
static_assert(sizeof(rsec_opened_content_t) == 28 && offsetof(rsec_opened_content_t, franking_key) == 8 && offsetof(rsec_opened_content_t, sender_credential) == 16 && offsetof(rsec_opened_content_t, authenticated) == 24 && offsetof(rsec_opened_content_t, duplicate) == 25);

namespace {

std::string hex(const uint8_t* data, size_t len)
{
  static constexpr char digits[] = "0123456789abcdef";
  std::string out;
  for (size_t i = 0; i < len; ++i) {
    out.push_back(digits[data[i] >> 4]);
    out.push_back(digits[data[i] & 15]);
  }
  return out;
}

std::string sha256(const rsec_buffer_t& buffer)
{
  uint8_t sum[SHA256_DIGEST_LENGTH];
  SHA256(buffer.data, buffer.len, sum);
  return hex(sum, sizeof sum);
}

}

int main()
{
  uint8_t drawn[32];
  if (RAND_bytes(drawn, sizeof drawn) != 1) {
    return 2;
  }
  std::printf("RAND_bytes            %s\n", hex(drawn, sizeof drawn).c_str());

  rsec_attachment_sealer_t* sealer = nullptr;
  rsec_buffer_t key{};
  rsec_buffer_t sealed{};
  const uint8_t plaintext[] = "the same plaintext on every run";
  if (rsec_attachment_sealer_create(&sealer) != RSEC_OK
      || rsec_attachment_key(sealer, &key) != RSEC_OK
      || rsec_attachment_seal(sealer, plaintext, sizeof plaintext, 1, &sealed) != RSEC_OK) {
    return 3;
  }
  std::printf("attachment key sha256 %s\n", sha256(key).c_str());
  std::printf("sealed chunk sha256   %s\n", sha256(sealed).c_str());

  const std::string credential = "probe:device";
  rsec_engine_config_t config{ reinterpret_cast<const uint8_t*>(credential.data()), credential.size(), 0x0003 };
  rsec_engine_t* engine = nullptr;
  rsec_buffer_t key_package{};
  if (rsec_engine_create(&config, &engine) != RSEC_OK
      || rsec_generate_key_package(engine, &key_package) != RSEC_OK) {
    return 4;
  }
  std::printf("key package sha256    %s\n", sha256(key_package).c_str());

  rsec_buffer_free_ptr(&key_package);
  rsec_engine_destroy(engine);
  rsec_buffer_free_ptr(&sealed);
  rsec_buffer_free_ptr(&key);
  rsec_attachment_sealer_destroy(sealer);
  return 0;
}

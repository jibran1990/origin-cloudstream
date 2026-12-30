#include "core/cloudstream_addon.h"
#include "core/net.h"
#include "core/json.h"
#include "platform/plat.h"
#include "screens/board.h"
#include "screens/settings.h"
#include <SDL2/SDL.h>
#include <stdio.h>
#include <string.h>

#ifdef __ANDROID__
static int started, pending, lastPort;
static Uint32 lastPollMs;
static char curUrl[128];
static cJSON *man;
static cJSON *merged;
static const cJSON *deviceAddon;
static const cJSON *srcSeen;
static int srcN, manVer, mergedVer;

static int is_cs_addon(const cJSON *ad) {
  return !strcmp(js_str(js_obj(ad, "manifest"), "id", ""), "local.origin.cloudstream");
}

static void on_man(int st, const unsigned char *b, size_t n, void *ud) {
  (void)ud;
  (void)n;
  pending = 0;
  cJSON *j = st == 200 ? net_json(b) : NULL;
  if (!cJSON_IsObject(j) || !js_arr(j, "resources") ||
      strcmp(js_str(j, "id", ""), "local.origin.cloudstream")) {
    net_json_free(j);
    return;
  }
  cJSON *old = man;
  man = j;
  manVer++;
  cJSON_Delete(old);
  board_addons_changed();
  settings_addons_changed();
}

static void fetch_manifest(int port) {
  if (port <= 0 || pending)
    return;
  snprintf(curUrl, sizeof curUrl, "http://127.0.0.1:%d/manifest.json", port);
  pending = net_get(curUrl, on_man, NULL) != 0;
}

void cloudstream_addon_start(void) {
  started = 1;
  lastPort = plat_cloudstream_port();
  lastPollMs = SDL_GetTicks();
  if (lastPort > 0)
    fetch_manifest(lastPort);
}

void cloudstream_addon_tick(void) {
  if (!started)
    return;
  Uint32 now = SDL_GetTicks();
  if (now - lastPollMs < 1000)
    return;
  lastPollMs = now;
  int port = plat_cloudstream_port();
  if (port <= 0)
    return;
  int dirty = plat_cloudstream_take_dirty();
  if (port != lastPort || !man || dirty) {
    lastPort = port;
    fetch_manifest(port);
  }
}

int cloudstream_addon_is_local(const cJSON *ad) {
  return ad && ad == deviceAddon;
}

cJSON *cloudstream_addons_merge(cJSON *raw) {
  if (!man || !curUrl[0])
    return raw;
  const cJSON *ad;
  if (raw)
    cJSON_ArrayForEach(ad, raw)
      if (is_cs_addon(ad))
        return raw;
  int n = raw ? cJSON_GetArraySize(raw) : 0;
  if (merged && srcSeen == raw && srcN == n && mergedVer == manVer)
    return merged;
  cJSON_Delete(merged);
  merged = raw ? cJSON_Duplicate(raw, 1) : cJSON_CreateArray();
  cJSON *e = cJSON_CreateObject();
  cJSON_AddStringToObject(e, "transportUrl", curUrl);
  cJSON_AddItemToObject(e, "manifest", cJSON_Duplicate(man, 1));
  cJSON_AddItemToArray(merged, e);
  deviceAddon = e;
  srcSeen = raw;
  srcN = n;
  mergedVer = manVer;
  return merged;
}
#else
void cloudstream_addon_start(void) {}
void cloudstream_addon_tick(void) {}
int cloudstream_addon_is_local(const cJSON *ad) {
  (void)ad;
  return 0;
}
cJSON *cloudstream_addons_merge(cJSON *raw) {
  return raw;
}
#endif

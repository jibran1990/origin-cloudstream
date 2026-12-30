/* Built-in CloudStream (.cs3) extension bridge (Android only).
   Connects Origin's addon router to the embedded local HTTP server started by
   tv.stremioorigin.app.cloudstream.CloudStreamBridge on 127.0.0.1:<port>.
   Kept strictly device-local (never synced to Stremio/Nuvio accounts). */
#ifndef SB_CLOUDSTREAM_ADDON_H
#define SB_CLOUDSTREAM_ADDON_H
#include "cJSON.h"

void cloudstream_addon_start(void);
void cloudstream_addon_tick(void);
int cloudstream_addon_is_local(const cJSON *ad);
cJSON *cloudstream_addons_merge(cJSON *raw);
#endif

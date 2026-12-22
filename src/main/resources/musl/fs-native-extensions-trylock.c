/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

/*
 * The one export infinite-canvas uses from fs-native-extensions: an advisory
 * POSIX record lock taken with fcntl(2). The published package ships glibc
 * prebuilds only, so the panel compiles this file on a musl host and installs
 * the result where require-addon looks for `prebuilds/<os>-<arch>-musl`.
 *
 * fcntl locks are released when the descriptor is closed or the process exits,
 * which is exactly the lifetime the caller needs. The remaining exports of the
 * real package (async lock waiting, sparse-file helpers) are never imported by
 * infinite-canvas, so they are not implemented here.
 */

#include <node_api.h>

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static napi_value throw_errno(napi_env env, const char *what) {
  char message[256];
  snprintf(message, sizeof message, "%s: %s", what, strerror(errno));
  napi_throw_error(env, NULL, message);
  return NULL;
}

static napi_value try_lock(napi_env env, napi_callback_info info) {
  size_t argc = 4;
  napi_value argv[4];
  if (napi_get_cb_info(env, info, &argc, argv, NULL, NULL) != napi_ok) {
    return NULL;
  }

  int32_t fd = -1;
  if (argc < 1 || napi_get_value_int32(env, argv[0], &fd) != napi_ok) {
    napi_throw_type_error(env, NULL, "fd must be a number");
    return NULL;
  }

  int64_t offset = 0;
  int64_t length = 0;
  bool exclusive = true;
  napi_valuetype type;

  if (argc > 1) {
    napi_typeof(env, argv[1], &type);
    if (type == napi_number) {
      napi_get_value_int64(env, argv[1], &offset);
    }
  }
  if (argc > 2) {
    napi_typeof(env, argv[2], &type);
    if (type == napi_number) {
      napi_get_value_int64(env, argv[2], &length);
    }
  }
  if (argc > 3) {
    napi_typeof(env, argv[3], &type);
    if (type == napi_boolean) {
      napi_get_value_bool(env, argv[3], &exclusive);
    }
  }

  struct flock lock;
  memset(&lock, 0, sizeof lock);
  lock.l_type = exclusive ? F_WRLCK : F_RDLCK;
  lock.l_whence = SEEK_SET;
  lock.l_start = (off_t) offset;
  lock.l_len = (off_t) length;

  napi_value result;
  if (fcntl(fd, F_SETLK, &lock) == 0) {
    napi_get_boolean(env, true, &result);
    return result;
  }
  if (errno == EACCES || errno == EAGAIN || errno == EDEADLK) {
    napi_get_boolean(env, false, &result);
    return result;
  }
  return throw_errno(env, "fcntl(F_SETLK)");
}

static napi_value initialize(napi_env env, napi_value exports) {
  napi_property_descriptor properties[] = {
      {"tryLock", NULL, try_lock, NULL, NULL, NULL, napi_default, NULL},
  };
  napi_define_properties(env, exports,
                         sizeof properties / sizeof properties[0], properties);
  return exports;
}

NAPI_MODULE(NODE_GYP_MODULE_NAME, initialize)

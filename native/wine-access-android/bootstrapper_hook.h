// SPDX-License-Identifier: LGPL-2.1-or-later
#pragma once
#include <windows.h>
#define BOOTSTRAPPER_STATE_MESSAGE L"WineAccessBootstrapperState"
#define BOOTSTRAPPER_STATE_PENDING L"WineAccessBootstrapperStatePending"
#define BOOTSTRAPPER_STATE_READY L"WineAccessBootstrapperStateReady"
void wine_access_query_bootstrapper_state(HWND window, HWND bridge);

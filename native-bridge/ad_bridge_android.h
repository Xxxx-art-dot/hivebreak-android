/*
===========================================================================
Hivebreak Android Port — Thread-Safe Start.io AdBridge Native Interface
Copyright (C) 2026 Hivebreak Contributors
Licensed under the GNU General Public License v3.0 (GPLv3).
===========================================================================
*/

#ifndef ENGINE_SYS_AD_BRIDGE_ANDROID_H_
#define ENGINE_SYS_AD_BRIDGE_ANDROID_H_

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Requests a full-screen Start.io interstitial if ready and off cooldown (3 min).
 * Call ONLY at safe non-gameplay transitions (match end/intermission, disconnect to menu).
 */
void AdBridge_ShowInterstitial( void );

/**
 * Requests a Start.io rewarded video if ready.
 * Reward completion is signaled asynchronously via AdBridge_ConsumeReward().
 */
void AdBridge_ShowRewarded( void );

/**
 * Thread-safe atomic consumption of a completed rewarded video grant.
 * Returns true once per completed rewarded video; intended strictly for cosmetic/support perks.
 */
bool AdBridge_ConsumeReward( void );

#ifdef __cplusplus
}
#endif

#endif // ENGINE_SYS_AD_BRIDGE_ANDROID_H_

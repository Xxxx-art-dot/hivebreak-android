/*
===========================================================================
Hivebreak Android Port — Thread-Safe Start.io AdBridge JNI Implementation
Copyright (C) 2026 Hivebreak Contributors
Licensed under the GNU General Public License v3.0 (GPLv3).
===========================================================================
*/

#include "common/Common.h"
#include "ad_bridge_android.h"

#include <atomic>

#ifdef __ANDROID__
#include <jni.h>
#include <mutex>

namespace {

std::mutex gBridgeMutex;
JavaVM* gJvm = nullptr;
jclass gAdBridgeClass = nullptr;
jmethodID gShowInterstitialMethod = nullptr;
jmethodID gShowRewardedMethod = nullptr;
std::atomic<bool> gPendingReward{ false };

void CallBridgeVoid( jmethodID method )
{
	JavaVM* jvm = nullptr;
	jclass bridgeClass = nullptr;
	{
		std::lock_guard<std::mutex> lock( gBridgeMutex );
		jvm = gJvm;
		bridgeClass = gAdBridgeClass;
	}

	if ( !jvm || !bridgeClass || !method )
	{
		return;
	}

	JNIEnv* env = nullptr;
	bool attached = false;
	jint envStatus = jvm->GetEnv( reinterpret_cast<void**>( &env ), JNI_VERSION_1_6 );
	if ( envStatus == JNI_EDETACHED )
	{
		if ( jvm->AttachCurrentThread( &env, nullptr ) != JNI_OK || !env )
		{
			return;
		}
		attached = true;
	}
	else if ( envStatus != JNI_OK || !env )
	{
		return;
	}

	env->CallStaticVoidMethod( bridgeClass, method );
	if ( env->ExceptionCheck() )
	{
		env->ExceptionDescribe();
		env->ExceptionClear();
	}

	if ( attached )
	{
		jvm->DetachCurrentThread();
	}
}

} // namespace

extern "C" JNIEXPORT __attribute__( ( visibility( "default" ) ) ) void JNICALL
Java_com_hivebreak_game_AdBridge_nativeRegisterBridge( JNIEnv* env, jclass clazz )
{
	if ( !env || !clazz )
	{
		return;
	}

	JavaVM* jvm = nullptr;
	if ( env->GetJavaVM( &jvm ) != JNI_OK || !jvm )
	{
		return;
	}

	jmethodID showInterstitial = env->GetStaticMethodID( clazz, "showInterstitialIfReady", "()V" );
	if ( env->ExceptionCheck() )
	{
		env->ExceptionClear();
		showInterstitial = nullptr;
	}

	jmethodID showRewarded = env->GetStaticMethodID( clazz, "showRewardedVideo", "()V" );
	if ( env->ExceptionCheck() )
	{
		env->ExceptionClear();
		showRewarded = nullptr;
	}

	jclass globalCls = static_cast<jclass>( env->NewGlobalRef( clazz ) );
	if ( !globalCls )
	{
		return;
	}

	jclass oldCls = nullptr;
	{
		std::lock_guard<std::mutex> lock( gBridgeMutex );
		oldCls = gAdBridgeClass;
		gJvm = jvm;
		gAdBridgeClass = globalCls;
		gShowInterstitialMethod = showInterstitial;
		gShowRewardedMethod = showRewarded;
	}

	if ( oldCls )
	{
		env->DeleteGlobalRef( oldCls );
	}
}

extern "C" JNIEXPORT __attribute__( ( visibility( "default" ) ) ) void JNICALL
Java_com_hivebreak_game_AdBridge_onRewardGranted( JNIEnv*, jclass )
{
	gPendingReward.store( true, std::memory_order_release );
}

extern "C" void AdBridge_ShowInterstitial( void )
{
	jmethodID method = nullptr;
	{
		std::lock_guard<std::mutex> lock( gBridgeMutex );
		method = gShowInterstitialMethod;
	}
	CallBridgeVoid( method );
}

extern "C" void AdBridge_ShowRewarded( void )
{
	jmethodID method = nullptr;
	{
		std::lock_guard<std::mutex> lock( gBridgeMutex );
		method = gShowRewardedMethod;
	}
	CallBridgeVoid( method );
}

extern "C" bool AdBridge_ConsumeReward( void )
{
	return gPendingReward.exchange( false, std::memory_order_acq_rel );
}

#else

extern "C" void AdBridge_ShowInterstitial( void ) {}
extern "C" void AdBridge_ShowRewarded( void ) {}
extern "C" bool AdBridge_ConsumeReward( void ) { return false; }

#endif

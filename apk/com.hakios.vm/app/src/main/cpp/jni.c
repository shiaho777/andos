#include "guest_run.h"
#include "ring.h"

#include <jni.h>
#include <unistd.h>

int hakios_hook_virtmgr(void);
void hakios_set_lib_dir(const char *dir);

jint
Java_com_hakios_vm_HakiosHost_hookVirtmgr(JNIEnv *env, jclass cls, jstring dir)
{
	const char *utf = dir != NULL ? (*env)->GetStringUTFChars(env, dir, NULL) : NULL;

	(void)cls;
	hakios_set_lib_dir(utf);
	if (utf != NULL) {
		(*env)->ReleaseStringUTFChars(env, dir, utf);
	}
	return hakios_hook_virtmgr();
}

jint
Java_com_hakios_vm_HakiosHost_kvmOpen(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return hakios_kvm_open();
}

jint
Java_com_hakios_vm_HakiosHost_step3Clear(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return (jint)hakios_bootstub_present(NULL);
}

jstring
Java_com_hakios_vm_HakiosHost_guestReport(JNIEnv *env, jclass cls)
{
	(void)cls;
	return (*env)->NewStringUTF(env, hakios_guest_report());
}

jint
Java_com_hakios_vm_HakiosHost_guestClear(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return (jint)hakios_guest_clear();
}

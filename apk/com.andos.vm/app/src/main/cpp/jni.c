#include "guest_run.h"
#include "ring.h"

#include <jni.h>
#include <unistd.h>

int andos_hook_virtmgr(void);
void andos_set_lib_dir(const char *dir);

jint
Java_com_andos_vm_AndOSHost_hookVirtmgr(JNIEnv *env, jclass cls, jstring dir)
{
	const char *utf = dir != NULL ? (*env)->GetStringUTFChars(env, dir, NULL) : NULL;

	(void)cls;
	andos_set_lib_dir(utf);
	if (utf != NULL) {
		(*env)->ReleaseStringUTFChars(env, dir, utf);
	}
	return andos_hook_virtmgr();
}

jint
Java_com_andos_vm_AndOSHost_kvmOpen(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return andos_kvm_open();
}

jint
Java_com_andos_vm_AndOSHost_step3Clear(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return (jint)andos_bootstub_present(NULL);
}

jstring
Java_com_andos_vm_AndOSHost_guestReport(JNIEnv *env, jclass cls)
{
	(void)cls;
	return (*env)->NewStringUTF(env, andos_guest_report());
}

jint
Java_com_andos_vm_AndOSHost_guestClear(JNIEnv *env, jclass cls)
{
	(void)env;
	(void)cls;
	return (jint)andos_guest_clear();
}

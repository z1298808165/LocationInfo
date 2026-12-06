package com.locationinfo.app.xposed.util

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Small reflection helper used by every hook. All helpers are defensive: they never throw, they
 * return null / false instead, because a hook must never crash the target process.
 */
object Reflect {

  fun resolveClass(name: String, loader: ClassLoader?): Class<*>? =
      try {
        Class.forName(name, false, loader ?: Reflect::class.java.classLoader)
      } catch (t: Throwable) {
        try {
          Class.forName(name, false, ClassLoader.getSystemClassLoader())
        } catch (t2: Throwable) {
          null
        }
      }

  fun classes(name: String, loader: ClassLoader?): List<Class<*>> {
    val list = ArrayList<Class<*>>(2)
    resolveClass(name, loader)?.let { list += it }
    if (loader != null) {
      try {
        val c = Class.forName(name, false, loader)
        if (list.none { it === c }) list += c
      } catch (_: Throwable) {}
    }
    return list
  }

  fun method(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? =
      try {
        clazz.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
      } catch (t: Throwable) {
        null
      }

  fun anyMethod(clazz: Class<*>, name: String): List<Method> =
      try {
        clazz.declaredMethods.filter { it.name == name }.onEach { it.isAccessible = true }
      } catch (t: Throwable) {
        emptyList()
      }

  /** Finds a method by name and a predicate over parameter types. */
  fun methodMatching(
      clazz: Class<*>,
      name: String,
      predicate: (Array<Class<*>>) -> Boolean,
  ): Method? = anyMethod(clazz, name).firstOrNull { predicate(it.parameterTypes) }

  fun methodAnyName(clazz: Class<*>, vararg names: String): Method? {
    for (n in names) anyMethod(clazz, n).firstOrNull()?.let {
      return it
    }
    return null
  }

  fun allMethods(clazz: Class<*>): List<Method> =
      try {
        generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .onEach { it.isAccessible = true }
            .toList()
      } catch (t: Throwable) {
        emptyList()
      }

  fun field(clazz: Class<*>, name: String): Field? =
      try {
        generateSequence(clazz) { it.superclass }
            .mapNotNull { c ->
              runCatching { c.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            }
            .firstOrNull()
      } catch (t: Throwable) {
        null
      }

  fun fieldsOfType(clazz: Class<*>, type: Class<*>): List<Field> =
      try {
        generateSequence(clazz) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filter { it.type == type && !Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }
            .toList()
      } catch (t: Throwable) {
        emptyList()
      }

  fun getField(instance: Any, name: String): Any? =
      try {
        field(instance.javaClass, name)?.get(instance)
      } catch (t: Throwable) {
        null
      }

  fun setField(instance: Any, name: String, value: Any?): Boolean =
      try {
        val f = field(instance.javaClass, name) ?: return false
        f.isAccessible = true
        f.set(instance, value)
        true
      } catch (t: Throwable) {
        false
      }

  fun setStaticField(clazz: Class<*>, name: String, value: Any?): Boolean =
      try {
        val f = clazz.getDeclaredField(name)
        f.isAccessible = true
        f.set(null, value)
        true
      } catch (t: Throwable) {
        false
      }

  fun newReflectiveInstance(clazz: Class<*>, vararg args: Any?): Any? {
    val constructors =
        try {
          clazz.declaredConstructors
        } catch (t: Throwable) {
          return null
        }
    for (ctor in constructors) {
      if (matches(ctor.parameterTypes, args)) {
        try {
          ctor.isAccessible = true
          return ctor.newInstance(*args)
        } catch (_: Throwable) {}
      }
    }
    // Second pass: try to coerce numeric primitives.
    for (ctor in constructors) {
      if (ctor.parameterCount != args.size) continue
      try {
        ctor.isAccessible = true
        return ctor.newInstance(*coerce(ctor.parameterTypes, args))
      } catch (_: Throwable) {}
    }
    return null
  }

  /** Builds an instance choosing the constructor with the fewest parameters that accepts [args]. */
  fun constructLenient(clazz: Class<*>, vararg args: Any?): Any? {
    val constructors =
        try {
          clazz.declaredConstructors.sortedBy { it.parameterCount }
        } catch (t: Throwable) {
          return null
        }
    for (ctor in constructors) {
      if (ctor.parameterCount < args.size) continue
      val padding =
          Array(ctor.parameterCount) { i ->
            args.getOrNull(i) ?: defaultValue(ctor.parameterTypes[i])
          }
      try {
        ctor.isAccessible = true
        return ctor.newInstance(*padding)
      } catch (_: Throwable) {}
    }
    return null
  }

  fun constructByTypes(clazz: Class<*>, types: Array<Class<*>>, args: Array<Any?>): Any? =
      try {
        val ctor = clazz.getDeclaredConstructor(*types)
        ctor.isAccessible = true
        ctor.newInstance(*args)
      } catch (t: Throwable) {
        null
      }

  fun call(target: Any?, method: Method, vararg args: Any?): Any? =
      try {
        method.isAccessible = true
        method.invoke(target, *args)
      } catch (t: Throwable) {
        null
      }

  fun callByName(target: Any?, name: String, vararg args: Any?): Any? {
    val candidates = allMethods(target?.javaClass ?: return null).filter { it.name == name }
    for (m in candidates) {
      if (m.parameterCount != args.size) continue
      try {
        return m.invoke(target, *args)
      } catch (_: Throwable) {}
    }
    return null
  }

  fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
    val candidates =
        try {
          clazz.declaredMethods.filter { it.name == name }
        } catch (t: Throwable) {
          return null
        }
    for (m in candidates) {
      if (m.parameterCount != args.size || !Modifier.isStatic(m.modifiers)) continue
      try {
        m.isAccessible = true
        return m.invoke(null, *args)
      } catch (_: Throwable) {}
    }
    return null
  }

  fun defaultValue(type: Class<*>): Any? =
      when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> ' '
        else -> null
      }

  private fun matches(types: Array<Class<*>>, args: Array<out Any?>): Boolean {
    if (types.size != args.size) return false
    for (i in types.indices) {
      val value = args[i]
      if (value == null) {
        if (types[i].isPrimitive) return false
      } else if (!boxed(types[i]).isInstance(value)) {
        return false
      }
    }
    return true
  }

  private fun boxed(type: Class<*>): Class<*> =
      when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        else -> type
      }

  private fun coerce(types: Array<Class<*>>, args: Array<out Any?>): Array<Any?> =
      Array(types.size) { i ->
        val v = args.getOrNull(i)
        when (types[i]) {
          java.lang.Integer.TYPE -> (v as? Number)?.toInt() ?: 0
          java.lang.Long.TYPE -> (v as? Number)?.toLong() ?: 0L
          java.lang.Short.TYPE -> (v as? Number)?.toShort() ?: 0.toShort()
          java.lang.Byte.TYPE -> (v as? Number)?.toByte() ?: 0.toByte()
          java.lang.Float.TYPE -> (v as? Number)?.toFloat() ?: 0f
          java.lang.Double.TYPE -> (v as? Number)?.toDouble() ?: 0.0
          java.lang.Boolean.TYPE -> v as? Boolean ?: false
          else -> v
        }
      }

  fun constructorOf(clazz: Class<*>): Constructor<*>? =
      try {
        clazz.declaredConstructors.minByOrNull { it.parameterCount }?.apply { isAccessible = true }
      } catch (t: Throwable) {
        null
      }
}

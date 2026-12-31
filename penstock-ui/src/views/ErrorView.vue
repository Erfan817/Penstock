<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
const route = useRoute()
const forbidden = computed(() => route.path === '/403')
</script>

<template>
  <section class="panel error-view">
    <p class="eyebrow">{{ forbidden ? '403' : '404' }}</p>
    <h1>{{ route.meta.title }}</h1>
    <p class="muted">{{ forbidden ? '当前角色没有此页面的访问权限。' : '请检查地址，或从导航栏进入可用页面。' }}</p>
    <RouterLink to="/session">返回当前会话</RouterLink>
  </section>
</template>

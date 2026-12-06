<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import ViewState from '../components/ViewState.vue'
import { navigation } from '../router/navigation'

const route = useRoute()
const entry = computed(() => navigation.find((item) => item.name === route.name))
const description = computed(() => entry.value && 'description' in entry.value ? entry.value.description : '')
</script>

<template>
  <div>
    <div class="page-heading">
      <div><h1>{{ entry?.label }}</h1><p>{{ description }}</p></div>
    </div>
    <section class="surface pending-module">
      <ViewState kind="empty" title="此模块尚未开放"
        message="业务功能接入后，即可在这里开始操作。"
        action="返回经营概览" to="/overview" />
    </section>
  </div>
</template>

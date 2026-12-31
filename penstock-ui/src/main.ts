import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { createWebHistory } from 'vue-router'
import App from './App.vue'
import { makeRouter } from './router'
import './styles/main.css'

const router = makeRouter(createWebHistory())
router.afterEach(to => { document.title = `${to.meta.title} · Penstock` })
createApp(App).use(createPinia()).use(router).mount('#app')

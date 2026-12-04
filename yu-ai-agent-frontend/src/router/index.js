import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/Home.vue'),
    meta: {
      title: '云端 AI 论文写作助手',
      description: '按写作模块检索云端文献库，生成带引用核验的段落草稿，导出 BibTeX 与 Markdown 参考文献'
    }
  },
  // 以下两个路由保留作教程对照组：代码仍在，但已从首页入口下线
  {
    path: '/love-master',
    name: 'LoveMaster',
    component: () => import('../views/LoveMaster.vue'),
    meta: {
      title: 'AI恋爱大师（教程演示）',
      description: '教程原有演示：Spring AI Advisor 与自动增强 RAG'
    }
  },
  {
    path: '/super-agent',
    name: 'SuperAgent',
    component: () => import('../views/SuperAgent.vue'),
    meta: {
      title: 'AI超级智能体（教程演示）',
      description: '教程原有演示：ReAct 智能体与工具调用'
    }
  },
  {
    path: '/paper-assistant',
    name: 'PaperAssistant',
    component: () => import('../views/PaperAssistant.vue'),
    meta: {
      title: 'AI 论文写作助手 - 云端',
      description: '按引言 / 相关工作 / 方法 / 实验 / 讨论检索云端文献库，生成可核验引用的写作草稿'
    }
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// 全局导航守卫，设置文档标题
router.beforeEach((to, from, next) => {
  // 设置页面标题
  if (to.meta.title) {
    document.title = to.meta.title
  }
  next()
})

export default router 
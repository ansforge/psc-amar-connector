job "async-listener" {
  datacenters = ["${datacenter}"]
  type = "service"
  namespace = "${nomad_namespace}"

  vault {
    policies = ["psc-ecosystem"]
    change_mode = "restart"
  }

  affinity {
    attribute = "$\u007Bnode.class\u007D"
    value = "standard"
  }

  group "async-listener-services" {
    count = "1"

    update {
      max_parallel = 1
      min_healthy_time = "30s"
      progress_deadline = "5m"
      healthy_deadline = "2m"
    }

    network {
      mode = "host"
      port "http" {
        to = 8080
      }
    }

     task "async-listener" {
      restart {
        attempts = 3
        delay = "60s"
        interval = "1h"
        mode = "fail"
      }
      driver = "docker"
      user = "root"

      env {
        JAVA_TOOL_OPTIONS = "-Dspring.config.location=/secrets/application.properties -Xms256m -Xmx512m -XX:+UseG1GC"

      }
      config {
        image = "${artifact.image}:${artifact.tag}"
        ports = ["http"]
      }
      template {
        data = <<EOF
server.servlet.context-path=/psc-amar-connector
{{ range service "${nomad_namespace}-psc-rabbitmq" }}
spring.rabbitmq.host={{ .Address }}
spring.rabbitmq.port={{ .Port }}{{ end }}
spring.rabbitmq.username={{ with secret "psc-ecosystem/${nomad_namespace}/rabbitmq" }}{{ .Data.data.user }}
spring.rabbitmq.password={{ .Data.data.password }}{{ end }}
spring.rabbitmq.listener.simple.default-requeue-rejected=false
spring.rabbitmq.listener.simple.prefetch=5
spring.rabbitmq.listener.simple.missing-queues-fatal=false
amar.retry.max-attempts=7
amar.retry.initial-delay-ms=1000
amar.retry.max-delay-ms=30000
amar.min-interval-ms=100
in.amar.url={{ with secret "psc-ecosystem/${nomad_namespace}/amar" }}{{ .Data.data.amar_api_url }}{{ end }}
in.amar.api.key={{ with secret "psc-ecosystem/${nomad_namespace}/amar" }}{{ .Data.data.ans_api_key }}{{ end }}
{{ range service "${nomad_namespace}-psc-api-maj-v2" }}psc.api.url=http://{{ .Address }}:{{ .Port }}/psc-api-maj/api{{ end }}
amar.production.ready={{ with secret "psc-ecosystem/${nomad_namespace}/amar" }}{{ .Data.data.send_to_amar }}{{ end }}
amar.cert.path=/secrets/amar-cert.pem
amar.key.path=/secrets/amar-key.pem
EOF
        destination = "secrets/application.properties"
      }
      template {
        data = <<EOH
{{ with secret "psc-ecosystem/${nomad_namespace}/amar" }}{{ .Data.data.amar_client_certificate }}{{ end }}
EOH
        destination = "secrets/amar-cert.pem"
      }
      template {
        data = <<EOH
{{ with secret "psc-ecosystem/${nomad_namespace}/amar" }}{{ .Data.data.amar_client_private_key }}{{ end }}
EOH
        destination = "secrets/amar-key.pem"
      }
      resources {
        cpu = 100
        memory = 640
      }
      service {
        name = "$\u007BNOMAD_NAMESPACE\u007D-$\u007BNOMAD_JOB_NAME\u007D"
        port = "http"
        check {
          type = "tcp"
          port = "http"
          interval = "30s"
          timeout = "2s"
          failures_before_critical = 5
        }
      }
    }
    task "log-shipper" {
      driver = "docker"
      restart {
        interval = "30m"
        attempts = 5
        delay    = "15s"
        mode     = "delay"
      }
      meta {
        INSTANCE = "$\u007BNOMAD_ALLOC_NAME\u007D"
      }
      template {
        data = <<EOH
LOGSTASH_HOST = {{ range service "${nomad_namespace}-logstash" }}{{ .Address }}:{{ .Port }}{{ end }}
ENVIRONMENT = "${datacenter}"
EOH
        destination = "local/file.env"
        env = true
      }
      config {
        image = "${registry_path}/filebeat:7.14.2"
      }
    }
  }
}

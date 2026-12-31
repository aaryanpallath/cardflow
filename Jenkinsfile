// CI/CD for cardflow: test -> build image -> validate infrastructure -> (optional) deploy to the kind cluster.
pipeline {
    agent any
    parameters {
        booleanParam(name: 'DEPLOY', defaultValue: false, description: 'Load the image into kind and terraform apply')
    }
    environment {
        IMAGE = "cardflow-api:build-${env.BUILD_NUMBER}"
    }
    stages {
        stage('Unit + integration tests') {
            steps {
                dir('api') {
                    sh './mvnw -B test'
                }
            }
            post {
                always {
                    junit 'api/target/surefire-reports/*.xml'
                }
            }
        }
        stage('Build image') {
            steps {
                sh 'docker build -t "$IMAGE" api'
            }
        }
        stage('Terraform fmt + validate') {
            steps {
                dir('infra/terraform') {
                    sh 'terraform init -backend=false -input=false'
                    sh 'terraform fmt -check'
                    sh 'terraform validate'
                }
            }
        }
        stage('Deploy to kind') {
            when { expression { params.DEPLOY } }
            steps {
                sh 'kind load docker-image "$IMAGE" --name cardflow'
                dir('infra/terraform') {
                    // Deploys a separate "cardflow-ci" stack (own namespace, NodePort 30081) so CI never
                    // touches the stack managed from a developer machine. State persists in JENKINS_HOME;
                    // the kubeconfig uses the cluster's internal address on the shared "kind" network.
                    sh 'terraform apply -auto-approve -input=false -state=/var/jenkins_home/cardflow-ci.tfstate -var namespace=cardflow-ci -var node_port=30081 -var image="$IMAGE" -var app_version="build-$BUILD_NUMBER"'
                }
                sh 'curl -fsS http://cardflow-control-plane:30081/api/version | grep -q "\\"build-$BUILD_NUMBER\\""'
            }
        }
    }
}
